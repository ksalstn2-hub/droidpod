package main

import (
	"strings"
	"testing"
)

func TestBatchWaitValidation(t *testing.T) {
	type obj = map[string]any
	check := func(action string, m obj, valid bool) {
		t.Helper()
		pe := validateActionArgs(action, action, m)
		if (pe == nil) != valid || (pe != nil && pe.Code != "invalid_args") {
			t.Errorf("%s %v valid=%v: %+v", action, m, valid, pe)
		}
	}
	check("wait_for_text", obj{"text": "Done"}, true)
	check("wait_for_text", obj{"text": "Done", "gone": true, "exact": true, "timeout_ms": int64(10000)}, true)
	for _, m := range []obj{{}, {"text": "  \u200b"}, {"text": "Done", "timeout_ms": 10001}, {"text": "Done", "gone": "yes"}, {"text": "Done", "extra": true}} {
		check("wait_for_text", m, false)
	}
	check("batch", obj{}, false)
	steps := []any{}
	for n := 0; n <= 9; n++ {
		check("batch", obj{"steps": steps}, n >= 1 && n <= 8)
		steps = append(steps, obj{"action": "sleep", "args": obj{"ms": float64(2000)}})
	}
	for _, step := range []any{
		nil, obj{}, obj{"action": "batch"}, obj{"action": "update"}, obj{"action": "clipboard"}, obj{"action": "files"},
		obj{"action": "get_tree", "foo": true}, obj{"action": "get_tree", "args": false},
		obj{"action": "sleep"}, obj{"action": "sleep", "args": obj{}}, obj{"action": "sleep", "args": obj{"ms": 2001}},
		obj{"action": "sleep", "args": obj{"ms": 1.5}}, obj{"action": "sleep", "args": obj{"ms": 1, "x": true}},
		obj{"action": "key", "args": obj{"key": "paste"}}, obj{"action": "key", "args": obj{"key": "select_all"}},
		obj{"action": "global_action", "args": obj{"action": "wake"}}, obj{"action": "click", "args": obj{"text": "Go", "return_screenshot": true}},
		obj{"action": "wait_for_text", "args": obj{"text": " "}},
	} {
		check("batch", obj{"steps": []any{obj{"action": "get_tree"}, step}}, false)
	}
	if phoneBudgetFor("batch") != 45000 || phoneBudgetFor("wait_for_text") != 15000 || safeRPCAction("batch") != "batch" || safeRPCAction("wait_for_text") != "wait_for_text" {
		t.Error("unexpected RPC budgets or names")
	}
}

func TestBatchWaitDeclarations(t *testing.T) {
	decl := apiDeclarations("phone")
	for _, want := range []string{
		"waitForText(text: string | WaitForTextOptions, options?: Partial<WaitForTextOptions>): WaitForTextResult",
		"interface WaitForTextResult", "batch(options: BatchOptions): BatchResult", "interface BatchResult",
		"timeout_ms?: number", `steps: { action: "tap_text"`, "args?: object }[]",
	} {
		if !strings.Contains(decl, want) {
			t.Errorf("missing %q", want)
		}
	}
	if !strings.Contains(scriptGuide("phone.waitForText"), "timeout_ms 0–10000") {
		t.Error("missing timeout range")
	}
}

func TestBatchWaitTypecheck(t *testing.T) {
	checker := newTSChecker()
	for code, valid := range map[string]bool{
		`phone.waitForText("Done")`:                                        true,
		`phone.waitForText("Done",{gone:true,exact:true,timeout_ms:1000})`: true,
		`return phone.batch({steps:[{action:"tap_text",args:{text:"Next"}},{action:"wait_for_text",args:{text:"Done"}}]})`: true,
		`return phone.batch({steps:[{action:"sleep",args:{ms:100}}], return_screen:false})`:                                true,
		`return phone.waitForText(123)`:      false,
		`return phone.batch({steps:"nope"})`: false,
	} {
		if _, failure := checker.check(t.Context(), tsRequest{Code: code, Target: "phone", APIRev: scriptAPIVersion}); (failure == nil) != valid {
			t.Errorf("%s valid=%v: %v", code, valid, failure)
		}
	}
}

func TestBatchWaitForwarding(t *testing.T) {
	for _, tc := range []struct{ action, code, want string }{
		{"wait_for_text", `return phone.waitForText("Done")`, `"matched":false`},
		{"batch", `return phone.batch({steps:[{action:"tap_text",args:{text:"Send"}}]})`, `"stopped_at":0`},
	} {
		t.Run(tc.action, func(t *testing.T) {
			b := &scriptBridge{}
			app := newBridgeApp(t, func(req bridgeRequest) any {
				b.record(req)
				switch req.Action {
				case "wait_for_text":
					return map[string]any{"matched": false, "waited_ms": 3000, "screen": map[string]any{"format": "lite", "tree": "Loading"}}
				case "batch":
					return map[string]any{"ok": false, "outcome": outcomeNotSent, "stopped_at": 0, "results": []any{map[string]any{"action": "tap_text", "error_code": "no_match", "outcome": outcomeNotSent}}}
				}
				return nil
			})
			out := runTestScript(t, app, fullCaller, tc.code, nil)
			if out["ok"] != true || !strings.Contains(testJSONV1(out["result"]), tc.want) {
				t.Fatalf("result: %v", out)
			}
			if b.count(tc.action) != 1 {
				t.Fatalf("actions: %v", b.list())
			}
			b.mu.Lock()
			count := len(b.params)
			params := b.params[0]
			b.mu.Unlock()
			if count != 1 {
				t.Fatalf("got %d calls", count)
			}
			if tc.action == "wait_for_text" {
				if params["text"] != "Done" {
					t.Fatalf("params: %v", params)
				}
			} else if got := testJSONV1(params["steps"]); !strings.Contains(got, `"action":"tap_text"`) || !strings.Contains(got, `"text":"Send"`) {
				t.Fatalf("steps: %s", got)
			}
		})
	}
}
