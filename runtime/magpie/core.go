// 此文件通过 Go overlay 编入固定版 Magpie internal/gateway，见 licenses/Magpie-MIT.txt。
package gateway

import (
	"encoding/json"
	"errors"
	"github.com/tidwall/gjson"
	"github.com/yetone/magpie/internal/provider"
	"slices"
	"strconv"
	"strings"
)

const DouyaLimit = 12 << 20

var invalidFrame = errors.New("invalid request")

// ErrDouyaOutputCap 仅用于固定的本地拒绝标记，不向桥回显请求或供应商信息。
var ErrDouyaOutputCap = errors.New("模型输出上限与请求冲突")

// 仅接收协议、请求身份与本轮限制。无用户 URL、密钥、账号目录或可指定的上游。
type DouyaFrame struct {
	Version           int
	Mode, Model, From string
	Stream            bool
	OutputCap         mobileCapValue `json:"outputCap,omitempty"`
}

// 原样保存帧中的 JSON 标量，拒绝重复的上限，不让后一项覆盖先前较小的值。
type mobileCapValue string

func (cap *mobileCapValue) UnmarshalJSON(raw []byte) error {
	if *cap != "" {
		return invalidFrame
	}
	*cap = mobileCapValue(raw)
	return nil
}

func mobileProtocol(name string) provider.Protocol {
	switch name {
	case "chat":
		return provider.Chat
	case "responses":
		return provider.Responses
	case "messages":
		return provider.Anthropic
	case "gemini":
		return provider.Gemini
	}
	return ""
}

func mobileProvider(mode string, from provider.Protocol) (provider.Provider, error) {
	switch mode {
	case "deepseek", "openai":
		return provider.FromPreset(mode)
	case "deepseek-login":
		// 账号授权只走原有的 Messages 端点，不能扩展为 API Key 的所有端点。
		if from != provider.Anthropic {
			return provider.Provider{}, invalidFrame
		}
		p, err := provider.FromPreset("deepseek")
		p.Chat, p.Responses = "", ""
		return p, err
	case "magpie":
		// 用户的外部 Magpie 网关已经负责路由，保留客户端协议。
		mode = string(from)
		if from == provider.Anthropic {
			mode = "messages"
		}
	}
	const base = "https://provider.invalid"
	p := provider.Provider{ID: "mobile", Name: "Douya"}
	switch mode {
	case "chat":
		p.Chat = base
	case "responses":
		p.Responses = base
	case "messages":
		p.Anthropic = base
	case "gemini":
		p.Gemini = base
	default:
		return p, invalidFrame
	}
	return p, nil
}

// 拒绝重复路由字段和备选模型，同时核对转换前后的结算目标。
func mobileBound(proto provider.Protocol, model string, body []byte) bool {
	if len(body) == 0 || len(body) > DouyaLimit || !json.Valid(body) {
		return false
	}
	root := gjson.ParseBytes(body)
	if !root.IsObject() {
		return false
	}
	valid, named := true, false
	root.ForEach(func(k, v gjson.Result) bool {
		switch k.String() {
		case "models":
			valid = false
		case "model":
			valid = !named && v.Type == gjson.String && v.String() == model
			named = true
		}
		return valid
	})
	return valid && (named || proto == provider.Gemini)
}

// 每次仅生成一个已授权的请求，拒绝、超时和半截流均交回调用者，绝不自动重发。
func DouyaPrepare(f DouyaFrame, body []byte) (string, bool, []byte, error) {
	from := mobileProtocol(f.From)
	validVersion := f.Version == 1 && f.OutputCap == "" || f.Version == 2 && f.OutputCap != ""
	if !validVersion || f.Model == "" || strings.ContainsAny(f.Model, "\n\r\t") || from == "" || !mobileBound(from, f.Model, body) {
		return "", false, nil, invalidFrame
	}
	p, err := mobileProvider(f.Mode, from)
	if err != nil {
		return "", false, nil, invalidFrame
	}
	var limit int
	if f.Version == 2 {
		limit, err = mobileTokens(string(f.OutputCap), 1)
		if err != nil {
			return "", false, nil, err
		}
		// 与宿主既有 DeepSeek 托管账号的技术上限一致，不影响 API Key 渠道。
		if f.Mode == "deepseek-login" && limit > 131072 {
			return "", false, nil, ErrDouyaOutputCap
		}
		limit, _, err = mobileLimit(from, f.Mode, body, limit, false)
		if err != nil {
			return "", false, nil, err
		}
	}
	var server Server
	apis := server.usable(p, f.Model)
	if len(apis) == 0 {
		return "", false, nil, invalidFrame
	}
	to := apis[0]
	if slices.Contains(apis, from) {
		to = from
	}
	if p.OnMessages(f.Model) && slices.Contains(apis, provider.Anthropic) {
		to = provider.Anthropic
	}
	if from != to {
		// 工具历史、推理、图片和多轮请求通过 Magpie 的中间表示。
		req, err := parseTranslated(p, from, to, body, false)
		if err != nil || req == nil {
			return "", false, nil, invalidFrame
		}
		// 与 Magpie 的 translate 一致，转换时一律向上游要流，客户端是否汇总由桥决定。
		req.Stream = true
		body, err = buildFor(p, to, req, f.Model)
		if err != nil {
			return "", false, nil, invalidFrame
		}
	}
	// 同协议转发也要做厂商兼容处理，尤其是 Codex 的专用字段和 Claude 的工具回执。
	// 账号通道在宿主已经完成工具及思考块校验，仅允许修正工具 schema。
	if f.Mode == "deepseek" {
		switch to {
		case provider.Responses:
			body = forVendor(p, body, false)
			body = callItemIDs(body)
		case provider.Chat:
			body = developerAsSystem(body)
			body = textPartsAsString(body)
			body = toolImagesFollowToolMessages(body)
		case provider.Anthropic:
			body = deepseekReplayedCardsOut(p, to, body)
			body = thinkingOffUnlessAsked(body)
			if outputEffortAt(p.VendorHost(), f.Model) {
				body = withOutputEffort(body, deepseekEfforts)
			}
			if gjson.GetBytes(body, "thinking.type").String() == "enabled" {
				body = withThinkingOnToolTurns(body)
			}
		}
	}
	body = deepseekToolPatterns(p, to, body)
	body = deepseekTokenField(p, to, body)
	body = toolOneOfAsAnyOf(p, to, body)
	if to == provider.Gemini {
		body = googleToolRefLoops(to, body)
		body = geminiTypes(body, false)
	}
	if limit > 0 {
		_, body, err = mobileLimit(to, f.Mode, body, limit, true)
		if err != nil {
			return "", false, nil, err
		}
	}
	if !mobileBound(to, f.Model, body) {
		return "", false, nil, invalidFrame
	}
	stream := topGet(body, "stream").Bool()
	if to == provider.Gemini {
		stream = f.Stream || from != to
	}
	name := string(to)
	if to == provider.Anthropic {
		name = "messages"
	}
	return name, stream, body, nil
}

// 有上限时只校验与上限相关的协议字段。重复键、互斥别名和不支持的类型不能默默带过。
func mobileOne(obj gjson.Result, names ...string) (string, gjson.Result, error) {
	var key string
	var field gjson.Result
	var err error
	obj.ForEach(func(k, v gjson.Result) bool {
		for _, name := range names {
			if !strings.EqualFold(k.String(), name) {
				continue
			}
			if k.String() != name || key != "" {
				err = ErrDouyaOutputCap
				return false
			}
			key, field = name, v
			break
		}
		return true
	})
	return key, field, err
}

// 输出上限为正整数。Gemini 的思考预算另允许 -1（自动）和 0（关闭）。
func mobileTokens(raw string, minimum int64) (int, error) {
	n, err := strconv.ParseInt(raw, 10, 32)
	if err != nil || n < minimum {
		return 0, ErrDouyaOutputCap
	}
	return int(n), nil
}

// 只在明确设置上限时调用。取转换前和转换后各自更低的限制，不干预转译器的思考等级映射。
func mobileLimit(proto provider.Protocol, mode string, body []byte, limit int, write bool) (int, []byte, error) {
	container := gjson.ParseBytes(body)
	if !container.IsObject() {
		return 0, nil, invalidFrame
	}
	name, field, err := mobileOne(container, "max_tokens", "max_completion_tokens", "max_output_tokens", "maxOutputTokens")
	if err != nil {
		return 0, nil, err
	}
	var wrapper string
	var budget gjson.Result
	switch proto {
	case provider.Chat:
		if name != "" && name != "max_tokens" && name != "max_completion_tokens" {
			return 0, nil, ErrDouyaOutputCap
		}
		if name == "" {
			name = "max_tokens"
			if mode == "openai" {
				name = "max_completion_tokens"
			}
		}
	case provider.Responses:
		if name != "" && name != "max_output_tokens" {
			return 0, nil, ErrDouyaOutputCap
		}
		name = "max_output_tokens"
	case provider.Anthropic:
		if name != "" && name != "max_tokens" {
			return 0, nil, ErrDouyaOutputCap
		}
		name = "max_tokens"
	case provider.Gemini:
		if name != "" {
			return 0, nil, ErrDouyaOutputCap
		}
		key, config, e := mobileOne(container, "generationConfig", "generation_config")
		if e != nil {
			return 0, nil, e
		}
		if key == "" {
			wrapper, name = "generationConfig", "maxOutputTokens"
			break
		}
		if !config.IsObject() {
			return 0, nil, ErrDouyaOutputCap
		}
		container = config
		name, field, err = mobileOne(config, "maxOutputTokens", "max_output_tokens", "max_tokens", "max_completion_tokens")
		if err != nil || name != "" && name != "maxOutputTokens" && name != "max_output_tokens" {
			return 0, nil, ErrDouyaOutputCap
		}
		if name == "" {
			name = "maxOutputTokens"
			if key == "generation_config" {
				name = "max_output_tokens"
			}
		}
		_, thinking, e := mobileOne(config, "thinkingConfig", "thinking_config")
		if e != nil {
			return 0, nil, e
		}
		if thinking.IsObject() {
			_, budget, err = mobileOne(thinking, "thinkingBudget", "thinking_budget")
		}
	default:
		return 0, nil, invalidFrame
	}
	// Magpie 同时接收部分 Chat 客户端发送的 Messages 思考预算。
	if proto == provider.Chat || proto == provider.Anthropic {
		_, thinking, e := mobileOne(container, "thinking")
		if e != nil {
			return 0, nil, e
		}
		if thinking.IsObject() {
			_, budget, err = mobileOne(thinking, "budget_tokens")
		}
	}
	if err != nil {
		return 0, nil, err
	}

	var existing int
	if field.Raw != "" {
		existing, err = mobileTokens(field.Raw, 1)
		if err != nil {
			return 0, nil, err
		}
		limit = min(limit, existing)
	}
	if budget.Raw != "" {
		minimum := int64(1)
		if proto == provider.Gemini {
			minimum = -1
		}
		n, e := mobileTokens(budget.Raw, minimum)
		// 不缩减思考预算，也不把冲突的请求改成关闭思考后再发。
		if e != nil || n >= limit {
			return 0, nil, ErrDouyaOutputCap
		}
	}
	if !write || existing == limit {
		return limit, body, nil
	}

	// 只替换目标数值或在对象起始处补一个字段，保留工具入参、长整数、思考签名和原始编码。
	start, end := field.Index, field.Index+len(field.Raw)
	text := strconv.Itoa(limit)
	if field.Raw == "" {
		start = container.Index + 1
		end = start
		text = `"` + name + `":` + text
		if wrapper != "" {
			text = `"` + wrapper + `":{` + text + `}`
		}
		if !strings.HasPrefix(strings.TrimLeft(container.Raw[1:], " \n\r\t"), "}") {
			text += ","
		}
	}
	size := len(body) - (end - start) + len(text)
	if size > DouyaLimit || start < 0 || end > len(body) {
		return 0, nil, invalidFrame
	}
	patched := make([]byte, 0, size)
	patched = append(patched, body[:start]...)
	patched = append(patched, text...)
	return limit, append(patched, body[end:]...), nil
}
