package main

import (
	"bytes"
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"testing"
)

// The files in ../contract say what tsfunnel and the app agree on. These
// tests are tsfunnel's half of the check; the app's half is ContractTest.

// contractRows reads one of the contract tables: a row per line, fields
// separated by " | ", comments and blank lines left out.
func contractRows(t *testing.T, name string, fields int) [][]string {
	t.Helper()
	raw, err := os.ReadFile(filepath.Join("..", "contract", name))
	if err != nil {
		t.Fatalf("read contract file: %v", err)
	}
	var rows [][]string
	for i, line := range strings.Split(string(raw), "\n") {
		if strings.TrimSpace(line) == "" || strings.HasPrefix(line, "#") {
			continue
		}
		row := strings.Split(line, " | ")
		if len(row) != fields {
			t.Fatalf("%s line %d: want %d fields, got %d: %q", name, i+1, fields, len(row), line)
		}
		rows = append(rows, row)
	}
	return rows
}

func TestToolActionsMatchTheContract(t *testing.T) {
	screens := map[string]screenUse{"none": screenNone, "read": screenRead, "control": screenControl}
	inputs := map[string]bool{"yes": true, "no": false}
	listed := map[string]bool{}
	for _, row := range contractRows(t, "tool-actions.txt", 4) {
		tool, action := row[0], row[1]
		input, okInput := inputs[row[2]]
		screen, okScreen := screens[row[3]]
		if !okInput || !okScreen {
			t.Errorf("%s: input must be yes or no and screen none, read or control: %q", tool, row)
			continue
		}
		if listed[tool] {
			t.Errorf("%s is listed twice", tool)
		}
		listed[tool] = true
		spec, ok := toolActions[tool]
		if !ok {
			t.Errorf("%s is in the contract but tsfunnel has no such tool", tool)
			continue
		}
		if spec.action != action || spec.mutating != input || spec.screen != screen {
			t.Errorf("%s: contract says action=%s input=%v screen=%s, tsfunnel has action=%s input=%v screen=%d",
				tool, action, input, row[3], spec.action, spec.mutating, spec.screen)
		}
	}
	for tool := range toolActions {
		if !listed[tool] {
			t.Errorf("%s is a tool in tsfunnel but not in the contract", tool)
		}
	}
	for _, tool := range mcpTools {
		name, _ := tool["name"].(string)
		if !listed[name] {
			t.Errorf("%s is offered to clients but not in the contract", name)
		}
	}
	if len(mcpTools) != len(listed) {
		t.Errorf("tsfunnel offers %d tools, the contract lists %d", len(mcpTools), len(listed))
	}
}

// emitCall finds the format string of each emit call in the sources.
var emitCall = regexp.MustCompile(`\bemit\("((?:[^"\\]|\\.)*)"`)

// eventName is the part of an event line that says which event it is: up
// to and including the first "=", or the words before the first value.
func eventName(format string) string {
	cut := len(format)
	if i := strings.Index(format, "="); i >= 0 {
		cut = i + 1
	}
	if i := strings.Index(format, "%"); i >= 0 && i < cut {
		cut = i
	}
	return strings.TrimSpace(format[:cut])
}

func TestEmittedEventsMatchTheContract(t *testing.T) {
	listed := map[string]bool{}
	for _, row := range contractRows(t, "events.txt", 3) {
		name, app, example := row[0], row[1], row[2]
		if app != "handles" && app != "ignores" {
			t.Errorf("%s: the app column must be handles or ignores, got %q", name, app)
		}
		if !strings.HasPrefix(example, name) {
			t.Errorf("%s: the example %q does not start with the event's name", name, example)
		}
		if listed[name] {
			t.Errorf("%s is listed twice", name)
		}
		listed[name] = true
	}

	files, err := filepath.Glob("*.go")
	if err != nil {
		t.Fatal(err)
	}
	emitted := map[string]string{}
	for _, file := range files {
		if strings.HasSuffix(file, "_test.go") {
			continue
		}
		src, err := os.ReadFile(file)
		if err != nil {
			t.Fatal(err)
		}
		for _, m := range emitCall.FindAllSubmatch(src, -1) {
			emitted[eventName(string(m[1]))] = file
		}
	}
	if len(emitted) == 0 {
		t.Fatal("found no emit calls; has emit been renamed?")
	}
	var names []string
	for name := range emitted {
		names = append(names, name)
	}
	sort.Strings(names)
	for _, name := range names {
		if !listed[name] {
			t.Errorf("%s emits %q, which is not in the contract", emitted[name], name)
		}
	}
	for name := range listed {
		if _, ok := emitted[name]; !ok {
			t.Errorf("%q is in the contract but tsfunnel never emits it", name)
		}
	}
}

// checkRecorded compares what a client receives with the recorded file.
// CONTRACT_UPDATE=1 records it again.
func checkRecorded(t *testing.T, name string, got any) {
	t.Helper()
	var buf bytes.Buffer
	enc := json.NewEncoder(&buf)
	enc.SetEscapeHTML(false)
	enc.SetIndent("", "  ")
	if err := enc.Encode(got); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join("..", "contract", name)
	if os.Getenv("CONTRACT_UPDATE") == "1" {
		if err := os.WriteFile(path, buf.Bytes(), 0o644); err != nil {
			t.Fatal(err)
		}
		return
	}
	want, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("nothing is recorded for %s: %v", name, err)
	}
	if !bytes.Equal(want, buf.Bytes()) {
		wantLines := strings.Split(string(want), "\n")
		gotLines := strings.Split(buf.String(), "\n")
		for i := 0; i < len(wantLines) || i < len(gotLines); i++ {
			w, g := "(end)", "(end)"
			if i < len(wantLines) {
				w = wantLines[i]
			}
			if i < len(gotLines) {
				g = gotLines[i]
			}
			if w != g {
				t.Fatalf("%s differs from what clients received when it was recorded, first at line %d:\n  recorded: %s\n  now:      %s",
					name, i+1, w, g)
			}
		}
	}
}

func TestMCPInitializeIsAsRecorded(t *testing.T) {
	app := &App{}
	resp := app.handleRPC(context.Background(), map[string]any{"jsonrpc": "2.0", "id": 1, "method": "initialize"})
	checkRecorded(t, "mcp-initialize.json", resp)
}

func TestMCPToolsListIsAsRecorded(t *testing.T) {
	app := &App{}
	resp := app.handleRPC(context.Background(), map[string]any{"jsonrpc": "2.0", "id": 1, "method": "tools/list"})
	checkRecorded(t, "mcp-tools.json", resp)
}
