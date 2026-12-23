# The governance console's API, as the portal's client is written against it

**These files are not recordings of a real console.** They state what `GovernanceClient` sends
and what it expects back, written from the client itself. No real console was at hand when they
were written, so whether a real console agrees with them has not been checked (audit finding
P2-TEST-11). Until one of them carries a `recorded` note, treat them as the portal's side of the
contract only.

Each file in `exchanges/` is one exchange:

| Part | What |
| --- | --- |
| `about` | What the exchange is, in a sentence |
| `recorded` | `null`: written by hand. Otherwise where the answer was captured: console version and date |
| `call` | What the portal asks of its client (`lookup`, `submit` or `state`, with the arguments) |
| `request` | What goes on the wire: method, path, query, the headers that matter, the JSON body. Query values are given decoded; the client sends them form-encoded (a space as `+`, a comma as `%2C`) |
| `response` | What the console answers: status and JSON body |
| `portal` | What the client makes of the answer: the fields of its result, or the status and message of the error people see |

How they are used:

- `GovernanceContractTest` runs the real client once per file against a local HTTP server. The
  server compares what arrives with `request` (method, path, every query parameter, the listed
  headers, the body) and answers with `response`; the test then compares the client's result
  with `portal`.
- The stand-in consoles of `GovernanceClientTest`, `GovernedRequestsTest` and `GroupSearchTest`
  answer lookups and submissions with the `response` bodies of these files
  (`GovernanceContract.answer`), so the field names are written down in one place.

When a real exchange is at hand: put the captured status and body into `response` of the file
for that call (correct `request` too if the console needs something else), remove the token,
set `recorded`, and run `GovernanceContractTest`. A difference then fails that test instead of
showing up in a deployment.

The token in these files (`sdt_contract-test`) is a placeholder the test sets; it is not a
credential.
