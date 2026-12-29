// 此文件通过 Go overlay 编入固定版 Magpie internal/gateway，见 licenses/Magpie-MIT.txt。
package gateway

import (
	"encoding/json"
	"errors"
	"github.com/tidwall/gjson"
	"github.com/yetone/magpie/internal/provider"
	"slices"
	"strings"
)

const DouyaLimit = 12 << 20

var invalidFrame = errors.New("invalid request")

// 仅接收协议名称。无用户 URL、密钥、账号目录或可指定的上游。
type DouyaFrame struct {
	Version           int
	Mode, Model, From string
	Stream            bool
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
	if f.Version != 1 || f.Model == "" || strings.ContainsAny(f.Model, "\n\r\t") || from == "" || !mobileBound(from, f.Model, body) {
		return "", false, nil, invalidFrame
	}
	p, err := mobileProvider(f.Mode, from)
	if err != nil {
		return "", false, nil, invalidFrame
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
