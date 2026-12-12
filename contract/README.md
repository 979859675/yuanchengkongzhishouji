# What the two halves agree on

tsfunnel (Go) and the app (Java) are built separately and talk over a local
link. These files write down what each side expects of the other, and both
sides test against them, so a change on one side fails a test until the
other side and the file agree again.

| File | What it lists | Checked by |
| --- | --- | --- |
| `tool-actions.txt` | every MCP tool, the phone action it runs, whether it is an input, and how it uses the screen | `tsfunnel/contract_test.go`, the app's `ContractTest` |
| `events.txt` | every event line tsfunnel prints for the app, and whether the app acts on it | `tsfunnel/contract_test.go`, the app's `ContractTest` |
| `mcp-initialize.json` | the answer to MCP `initialize`, as a client receives it | `tsfunnel/contract_test.go` |
| `mcp-tools.json` | the answer to MCP `tools/list`: names, descriptions and schemas | `tsfunnel/contract_test.go` |

The two JSON files are recorded output. To record them again after a change
that is meant to be seen by clients:

    cd tsfunnel && CONTRACT_UPDATE=1 go test -run TestMCP ./...

and read the diff before committing it.
