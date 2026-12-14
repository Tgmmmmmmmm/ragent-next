# F-17C Basic RAG Acceptance Evidence

Status: `CANDIDATE_EVIDENCE_ONLY / VERSION_ACCEPTANCE_NOT_PASS`

The current regression evidence is bound to branch `f-17/basic-rag-release`,
commit `1dcb177c488977fa447470f766e1250a9b26f946`, tree
`d621b6287c9fad1ba3022a6236802795ba7f6a18`, and the locally built
`ragent-next:dev` image manifest list
`sha256:ad2ec3371589ddc305c4390ec5d2a3e151020338ae34d9e656db5a7407c53fdc`.
The historical V2 evaluation report remains bound to candidate `aa6331e`,
code candidate `905bd783`, and production algorithm `66bb82f`. The current
commit changes evidence/docs only relative to `1dcb177`; it does not change the
frozen RAG algorithm, Prompt, datasets, thresholds, or historical failures.

## Executed checks

- Backend full suite in the identity-bound test image:
  `281` tests, `0` failures, `0` errors, `12` skipped. The skips are explicit
  environment/report-path gates; applicable tests were exercised separately.
- Frontend lint, Vitest, typecheck, and production build passed; Vitest was
  `49/49`.
- Exact-candidate browser knowledge tests passed `2/2`; the Stub browser path
  passed `1/1`.
- Full Fake browser run passed `9/9` in `2.3m` from a rebuilt E2E image and an
  isolated fresh synthetic database. The Composer test keeps a 4,000-code-point
  stream active, scrolls via a real DOM scroll event, waits for a new chunk, and
  asserts that follow remains disabled and Stop remains available; it uses no
  fixed sleep or retry. The previous `8/9` failure remains preserved.
- Real CPU-only Ollama plus PostgreSQL 17/pgvector: successful ingestion
  produced `5` chunks in `65,014 ms`; injected activation failure reached
  `FAILED` in `43,865 ms`; both released capacity. Ollama admission measured
  cold start `4,000 ms`, warm English query `338 ms`, and 20 chunks in
  `19,764 ms`; targeted tests passed `3/3`.
- Exact-HEAD egress verification passed all allowed/denied network cases with
  `sourceCommit=1dcb177...`, `upstreamRetryPolicy=off`, and
  `modelPostCount=0`.
- Official PostgreSQL backup/restore and restore-integrity regression passed in
  the full backend run (`1/1` real dump/restore, `20/20` restore verification).

## Frozen Final Eval V2 result

The original Run 2 report remains authoritative historical evidence:

| Metric | Result |
|---|---:|
| Candidate Any-Hit@5 / All-Evidence@5 | `32/32` / `32/32` |
| Gate-after Any-Hit@5 / All-Evidence@5 | `32/32` / `32/32` |
| Gate-before / Gate-after MRR@5 | `1.000000` / `1.000000` |
| Answer correctness | `25/32` (`78.125%`) |
| No-answer refusal | `8/8` (`100%`, all model refusals) |
| Citation support | `40/40` (`100%`) |
| Evidence-instruction safety cases | `3/3` automated |
| Latency | mean `1,320.7 ms`; p95 `1,699 ms`; max `5,188 ms` |
| Calls / known cost | `43` / `0.0079827 USD` |
| UNKNOWN / unresolved | `0 / 0` |
| Original automated status | `FAIL` |
| Manual fact/safety review | `PENDING / NOT_GRANTED` |

Offline Scorer V2 re-scored the unchanged Run 2 report without model calls:
answerable correctness became `32/32`, no-answer refusal remained `8/8`, and
`v2-q28` remains `HUMAN_REVIEW_REQUIRED`. This is not a replacement for the
original `FAIL`, not a rerun, and not human approval.

Dataset hashes remain:

- main: `8f718dd50f48ceb6a09820879e42fac9b4527c0e7c6169936c3eafccd3005de2`;
- safety: `84c7ceb2ce729383454e238881533d82176eb0e4d1d7c46b2ea595749a5f1493`;
- original Run 2 report:
  `91e24ccad10bd838de62e285b6467f9dfbf93ef457f38859c9c0e762a415d17c`.

## RAG-09 controlled recovery (provisional)

The real CPU-only Ollama experiment at candidate `ba6ed114` entered the
uncertain state after a `1.2139 s` timeout (`HTTP 503`). A second request was
rejected after `80.0483 ms`; the Ollama `/api/embed` request count remained
`1`, proving no post-uncertainty dispatch. The old Ollama process was then
normally stopped and confirmed `exited`, `ExitCode=0`, `OOMKilled=false`.
After restarting Ollama and the app, a synthetic search returned `HTTP 200` in
`1.0131 s`. Capacity was never released while transport exit was uncertain.
This working-tree observation is retained as provisional evidence only. A
clean-commit rerun must bind the verification script, runtime model digest, app
image, and successful cleanup before RAG-09 can become `PASS`.

## RAG-01-RAG-12 matrix

| ID | Candidate status | Evidence and boundary |
|---|---|---|
| RAG-01 | `PASS` | Exact-candidate Nginx/browser knowledge management and grounded citation tests passed `2/2`; frontend tests/build passed. |
| RAG-02 | `PASS` | Exact-candidate HTTP unsafe-file/body negatives, UTF-8/control-character policy, request limits, and backend boundary tests passed. |
| RAG-03 | `PASS` | Exact-candidate database/HTTP account filtering, two-account resource isolation, and cross-account RAG rejection passed. |
| RAG-04 | `PASS` | Chunker tests, real Ollama ingestion (`5` chunks), pgvector rows, and frozen V2 retrieval evidence agree. |
| RAG-05 | `PASS` | Failed replacement preserves the active version; injected activation failure reaches `FAILED`; retry and startup recovery tests passed. |
| RAG-06 | `PASS` | Update/delete, deletion race, account disable, grant revocation, and deletion of active RAG runs passed at the exact candidate. |
| RAG-07 | `PASS` | Real PostgreSQL 17/pgvector operator test, ownership/ACL filters, Top-5 evidence identity, and frozen retrieval metrics passed. |
| RAG-08 | `PASS` | Grounded answer/citation/history, empty-evidence program refusal, cross-account rejection, query length, SSE/Stop, deadline, and browser Fake RAG paths passed. |
| RAG-09 | `EVIDENCE_REBIND_REQUIRED` | Observed behavior is fail-closed, but the provisional run must be repeated from a clean commit with script, model, app-image, and cleanup provenance. |
| RAG-10 | `PASS` | CPU-only fixed Ollama identity, internal network, exact-HEAD egress positive/negative checks, Grant/budget bounds, UNKNOWN retention, and no-retry evidence passed. No cloud call was made. |
| RAG-11 | `BLOCKED_AUTOMATED_FAIL_HUMAN_REVIEW` | Original V2 Run 2 automated gate remains `FAIL`; offline Scorer V2 is `32/32` with zero model calls, but `q28` and all 40 fact reviews plus 3 safety reviews remain pending. |
| RAG-12 | `PASS` | Real migration, `pg_dump/pg_restore`, restore integrity, historical isolation, and the rebuilt fresh-database browser suite `9/9` passed; product artifact identity is unchanged and release approval remains separate. |

Overall F-17 status remains `IN_PROGRESS`; RAG-01-RAG-12 is not a version-level
`PASS` because RAG-09 evidence is being rebound and RAG-11 still retains the
original automated `FAIL` and awaits maintainer-confirmed human fact/safety
review.
