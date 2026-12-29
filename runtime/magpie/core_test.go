// SPDX-License-Identifier: GPL-3.0-or-later
package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"strconv"
	"strings"
	"testing"
)

const testModel = "deepseek-flash"

var bodies = map[string]string{
	"chat":      `{"model":"deepseek-flash","stream":true,"messages":[{"role":"user","content":"样本"}]}`,
	"responses": `{"model":"deepseek-flash","stream":true,"input":[{"role":"user","content":"样本"}]}`,
	"messages":  `{"model":"deepseek-flash","stream":true,"messages":[{"role":"user","content":"样本"}]}`,
	"gemini":    `{"contents":[{"role":"user","parts":[{"text":"样本"}]}]}`,
}

func cappedInput(source string, limit int) string {
	field := map[string]string{
		"chat":      `"max_completion_tokens":%d`,
		"responses": `"max_output_tokens":%d`,
		"messages":  `"max_tokens":%d`,
		"gemini":    `"generationConfig":{"maxOutputTokens":%d}`,
	}
	return "{" + fmt.Sprintf(field[source], limit) + "," + bodies[source][1:]
}

func convert(t *testing.T, source, mode, cap, body string, conflict bool) (string, string) {
	t.Helper()
	version, extra := 1, ""
	if cap != "" {
		version, extra = 2, `,"outputCap":`+cap
	}
	header := fmt.Sprintf(`{"version":%d,"from":%q,"mode":%q,"model":%q,"stream":true%s}`, version, source, mode, testModel, extra)
	var out bytes.Buffer
	ok := run(strings.NewReader(header+"\n"+body), &out)
	if conflict {
		if ok || out.String() != "output_cap_conflict\n" {
			t.Fatal("应明确报告上限冲突，不交付请求正文")
		}
		return "", ""
	}
	if !ok {
		t.Fatal("合法的模型请求转换失败")
	}
	line, data, found := strings.Cut(out.String(), "\n")
	fields := strings.Split(line, " ")
	if !found || len(fields) != 3 || fields[2] != strconv.Itoa(len(data)) || !json.Valid([]byte(data)) {
		t.Fatal("返回帧格式错误")
	}
	return fields[0], data
}

func expectLimit(t *testing.T, name, data string, want int) {
	t.Helper()
	var body map[string]any
	if json.Unmarshal([]byte(data), &body) != nil {
		t.Fatal("请求体损坏")
	}
	if name != "gemini" && body["model"] != testModel {
		t.Fatal("模型被改变")
	}
	if name == "gemini" {
		if _, ok := body["generationConfig"]; ok {
			body, _ = body["generationConfig"].(map[string]any)
		} else {
			body, _ = body["generation_config"].(map[string]any)
		}
	}
	found := 0
	fields := map[string][]string{"chat": {"max_tokens", "max_completion_tokens"}, "messages": {"max_tokens"},
		"responses": {"max_output_tokens"}, "gemini": {"max_output_tokens", "maxOutputTokens"}}
	for _, field := range fields[name] {
		if value, ok := body[field]; ok {
			found++
			if value != float64(want) {
				t.Errorf("%s 实际为 %v，预期 %d", field, value, want)
			}
		}
	}
	if found != 1 {
		t.Fatal("上限字段缺失或重复")
	}
}

func TestMobileOutputMatrix(t *testing.T) {
	for source, input := range bodies {
		for mode := range bodies {
			for _, n := range []int{0, 71, 4096} {
				t.Run(fmt.Sprintf("%s-%s-%d", source, mode, n), func(t *testing.T) {
					body, want := input, 256
					if n > 0 {
						body, want = cappedInput(source, n), min(want, n)
					}
					name, data := convert(t, source, mode, "256", body, false)
					if mode != name || !strings.Contains(data, "样本") {
						t.Fatal("协议或正文丢失")
					}
					expectLimit(t, name, data, want)
				})
			}
		}
	}
}

func TestMobileOutputPresets(t *testing.T) {
	for _, mode := range []string{"openai", "deepseek", "magpie", "deepseek-login"} {
		for source := range bodies {
			if mode == "deepseek-login" && source != "messages" {
				continue
			}
			t.Run(mode+"-"+source, func(t *testing.T) {
				body := cappedInput(source, 69)
				original, _ := convert(t, source, mode, "", body, false)
				for _, pair := range [][2]int{{42, 42}, {800, 69}} {
					name, data := convert(t, source, mode, strconv.Itoa(pair[0]), body, false)
					if name != original {
						t.Fatal("不得更改实际目标协议")
					}
					expectLimit(t, name, data, pair[1])
				}
			})
		}
	}
	for _, mode := range []string{"openai", "deepseek", "chat"} {
		_, data := convert(t, "chat", mode, "100", bodies["chat"], false)
		want := "max_tokens"
		if mode == "openai" {
			want = "max_completion_tokens"
		}
		if !strings.Contains(data, want) {
			t.Fatal("默认字段错误")
		}
	}
}

func TestMobileOutputInvalid(t *testing.T) {
	for _, n := range []string{"null", "-1", "0", "1.0", "true", "2147483648", `"42"`} {
		convert(t, "chat", "chat", n, bodies["chat"], true)
		convert(t, "chat", "responses", "12", `{"model":"deepseek-flash","max_tokens":`+n+`}`, true)
	}
	for _, extra := range []string{
		`"max_tokens":9,"max_completion_tokens":8`, `"max_tokens":7,"max_tokens":7`, `"max_output_tokens":7`,
		`"max_tokens":91,"max\u005ftokens":12`,
	} {
		convert(t, "chat", "chat", "6", `{"model":"deepseek-flash",`+extra+"}", true)
	}
	for _, extra := range []string{
		`"generationConfig":null`, `"generationConfig":[]`, `"generationConfig":{},"generation_config":{}`,
		`"generationConfig":{"maxOutputTokens":5,"max_output_tokens":3}`, `"maxOutputTokens":4`,
		`"generationConfig":{"maxOutputTokens":0}`, `"generation_config":{"max_output_tokens":8.7}`,
	} {
		convert(t, "gemini", "gemini", "50", "{"+extra+"}", true)
	}
}

func TestMobileOutputNoReencoding(t *testing.T) {
	// 工具参数里的同名数字、长整数、中文与推理签名都不能改写。
	body := "  " + `{ "model":"deepseek-flash", "stream":true, "tool_calls":[{"max_tokens":80,"uid":9223372036854775809}], "reasoning_content":"答\\复", "max\u005ftokens" : 608 }` + " \n"
	_, uncapped := convert(t, "chat", "chat", "", body, false)
	_, lower := convert(t, "chat", "chat", "2000", body, false)
	_, capped := convert(t, "chat", "chat", "20", body, false)
	if uncapped != body || lower != body || capped != strings.Replace(body, ": 608", ": 20", 1) {
		t.Fatal("变更了其他字段或原有更小的值")
	}
	msg := `{"model":"deepseek-flash","max_tokens":4096,"messages":[{"role":"user","content":"文字"}],"thinking":{"type":"enabled"},"output_config":{"effort":"high"}}`
	_, data := convert(t, "messages", "deepseek-login", "3000", msg, false)
	if data != strings.Replace(msg, "4096", "3000", 1) {
		t.Fatal("托管账号的工具或推理配置被改写")
	}
}

func TestMobileOutputBudgets(t *testing.T) {
	body := `{"model":"deepseek-flash","max_tokens":4096,"thinking":{"type":"enabled","budget_tokens":1024},"messages":[{"role":"user","content":"样本"}]}`
	for _, mode := range []string{"chat", "messages"} {
		convert(t, "messages", mode, "1024", body, true)
		convert(t, "messages", mode, "10", body, true)
	}
	_, data := convert(t, "messages", "messages", "2048", body, false)
	if data != strings.Replace(body, "4096", "2048", 1) {
		t.Fatal("不应为了上限改写推理预算")
	}
	for _, budget := range []string{"0", "-1", "24", "75"} {
		query := `{"generation_config":{"max_output_tokens":72,"thinking_config":{"thinking_budget":` + budget + `}}}`
		_, got := convert(t, "gemini", "gemini", "60", query, budget == "75")
		if budget != "75" && got != strings.Replace(query, "72", "60", 1) {
			t.Fatal("错误改变思考模式")
		}
	}
}

func TestMobileOutputGenerated(t *testing.T) {
	// 转换器原本给 Messages 分配的默认值也是上限，不能被用户配置抬高。
	body := bodies["responses"]
	_, original := convert(t, "responses", "messages", "", body, false)
	_, higher := convert(t, "responses", "messages", "2147483647", body, false)
	if higher != original {
		t.Fatal("抬高了转译器默认上限")
	}
	// 实际转译会根据 high 生成显式思考预算，应在写出最终字节前再校验。
	complex := `{"reasoning":{"effort":"high"},"tools":[{"type":"function","name":"preview","description":"样本","parameters":{"type":"object","properties":{}}}],` + body[1:]
	for _, mode := range []string{"messages", "gemini"} {
		convert(t, "responses", mode, "128", complex, true)
		_, baseline := convert(t, "responses", mode, "", complex, false)
		name, got := convert(t, "responses", mode, "25000", complex, false)
		expectLimit(t, name, got, 25000)
		if !strings.Contains(got, "preview") || !strings.Contains(got, "24000") {
			t.Fatal("工具或思考预算丢失")
		}
		if mode == "messages" {
			got = strings.Replace(got, `"max_tokens":25000`, `"max_tokens":28096`, 1)
		} else {
			got = strings.Replace(got, `"maxOutputTokens":25000,`, "", 1)
		}
		if got != baseline {
			t.Fatal("输出上限以外的字节发生变化")
		}
	}
}

func TestMobileOutputGeminiContainers(t *testing.T) {
	for _, config := range []string{`"generationConfig":{}`, `"generationConfig": { "temperature":0.12 }`, `"generation_config":{  }`} {
		body := "  { " + config + "," + bodies["gemini"][1:]
		name, got := convert(t, "gemini", "gemini", "16", body, false)
		expectLimit(t, name, got, 16)
		if strings.Contains(body, "0.12") && !strings.Contains(got, "0.12") {
			t.Fatal("插入上限时覆盖了原有参数")
		}
	}
	for _, name := range []string{"messages", "chat", "responses", "gemini"} {
		body := `{"generation_config":{"max_output_tokens":42},` + bodies["gemini"][1:]
		target, got := convert(t, "gemini", name, "512", body, false)
		expectLimit(t, target, got, 42)
	}
}

func TestMobileOutputFrame(t *testing.T) {
	checkRejected := func(fields, mode, body string) {
		t.Helper()
		in := `{"mode":"` + mode + `","model":"deepseek-flash","from":"chat",` + fields + "}\n" + body
		var out bytes.Buffer
		if run(strings.NewReader(in), &out) || out.Len() != 0 {
			t.Fatal("错误的协议、路由或帧不能返回正文")
		}
	}
	for _, fields := range []string{`"version":1,"outputCap":128`, `"version":2`, `"version":3,"outputCap":128`, `"version":2,"outputCap":42,"outputCap":8192`} {
		checkRejected(fields, "chat", bodies["chat"])
	}
	for _, mode := range []string{"unknown", "deepseek-login"} {
		checkRejected(`"version":2,"outputCap":10`, mode, bodies["chat"])
	}
	checkRejected(`"version":2,"outputCap":10`, "chat", `{"model":"wrong"}`)
	convert(t, "messages", "deepseek-login", "131073", bodies["messages"], true)
	convert(t, "chat", "responses", "512", `{"model":"deepseek-flash","thinking":{"type":"enabled","budget_tokens":1024}}`, true)
}
