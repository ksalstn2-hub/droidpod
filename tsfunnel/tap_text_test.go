package main

import (
	"strings"
	"testing"
)

func TestTapTextContractAndTypes(t *testing.T) {
	if pe := validateActionArgs("tap_text", "phone.tapText", map[string]any{"text": "Send"}); pe != nil {
		t.Fatalf("text alone: %+v", pe)
	}
	if pe := validateActionArgs("tap_text", "phone.tapText", map[string]any{
		"text": "Send", "exact": true, "index": float64(1), "timeout_ms": float64(2000),
	}); pe != nil {
		t.Fatalf("all options: %+v", pe)
	}
	for _, m := range []map[string]any{
		{},
		{"text": "   "},
		{"text": "Send", "timeout_ms": float64(5001)},
		{"text": "Send", "index": float64(-1)},
		{"text": "Send", "exact": "yes"},
		{"text": "Send", "bogus": true},
	} {
		if pe := validateActionArgs("tap_text", "phone.tapText", m); pe == nil {
			t.Errorf("tap_text must refuse %v", m)
		}
	}
	if pe := validateActionArgs("get_tree", "phone.read", map[string]any{"format": "lite"}); pe != nil {
		t.Fatalf("get_tree lite: %+v", pe)
	}
	if pe := validateActionArgs("get_tree", "phone.read", map[string]any{"format": "xml"}); pe == nil {
		t.Error("get_tree xml must be refused")
	}
	decl := apiDeclarations("phone")
	for _, want := range []string{
		"tapText(text: string | TapTextOptions, options?: Partial<TapTextOptions>): TapTextResult",
		"interface LiteScreen",
		"read(options: ReadOptions & {format:'lite'}): LiteScreen",
		"timeout_ms?: number",
		`format?: "compact" | "lite" | "json"`,
	} {
		if !strings.Contains(decl, want) {
			t.Errorf("declarations omit %q", want)
		}
	}
	if !strings.Contains(scriptGuide("phone.tapText"), "timeout_ms 0–5000") {
		t.Errorf("guide omits the timeout range: %s", scriptGuide("phone.tapText"))
	}
}

func TestTapTextOptionsTypecheck(t *testing.T) {
	checker := newTSChecker()
	for _, code := range []string{
		`phone.tapText("Send")`,
		`phone.tapText("Send", {exact:true})`,
		`phone.tapText({text:"Send", index:0, timeout_ms:1000})`,
		`return phone.read({format:"lite"})`,
	} {
		if _, failure := checker.check(t.Context(), tsRequest{Code: code, Target: "phone", APIRev: scriptAPIVersion}); failure != nil {
			t.Errorf("%s: %v", code, failure)
		}
	}
	for _, code := range []string{
		`return phone.tapText({index:0})`,
		`return phone.tapText(123)`,
	} {
		if _, failure := checker.check(t.Context(), tsRequest{Code: code, Target: "phone", APIRev: scriptAPIVersion}); failure == nil {
			t.Errorf("%s must not typecheck", code)
		}
	}
}

func TestTapTextScriptForwardsAndReadsLite(t *testing.T) {
	b := &scriptBridge{}
	app := newBridgeApp(t, func(req bridgeRequest) any {
		b.record(req)
		switch req.Action {
		case "tap_text":
			return map[string]any{
				"outcome": outcomeSent, "method": "accessibility_action", "changed": true, "waited_ms": 42,
				"tapped": map[string]any{"class": "Button", "text": req.Params["text"]},
				"screen": map[string]any{"format": "lite", "tree": `[7]Button "Send" (10,20) click`, "node_count": 1, "package": "com.example"},
			}
		case "get_tree":
			return map[string]any{"screen": map[string]any{"format": "lite", "tree": `"Hello"`, "node_count": 1, "package": "com.example"}}
		}
		return nil
	})
	out := runTestScript(t, app, fullCaller, `return phone.tapText("Send")`, nil)
	if out["ok"] != true {
		t.Fatalf("tapText: %v", out)
	}
	if b.count("tap_text") != 1 {
		t.Fatalf("actions: %v", b.list())
	}
	b.mu.Lock()
	params := b.params[0]
	b.mu.Unlock()
	if params["text"] != "Send" {
		t.Fatalf("params = %v", params)
	}
	body := testJSONV1(out["result"])
	for _, want := range []string{`"outcome":"sent"`, `"changed":true`, `"format":"lite"`} {
		if !strings.Contains(body, want) {
			t.Errorf("result omits %s: %s", want, body)
		}
	}

	lite := runTestScript(t, app, fullCaller, `return phone.read({format:"lite"})`, nil)
	if lite["ok"] != true || !strings.Contains(testJSONV1(lite["result"]), `"format":"lite"`) {
		t.Fatalf("lite read: %v", lite)
	}
}
