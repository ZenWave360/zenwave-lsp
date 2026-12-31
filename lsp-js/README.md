# @zenwave360/lsp-js

The ZenWave language server for JavaScript runtimes: ZDL, ZFL, the architecture manifest, AsyncAPI,
OpenAPI and Avro. It is the Kotlin `lsp-core` compiled to JavaScript, speaking the Language Server
Protocol through `vscode-languageserver`.

The package ships two self-contained entry points. Neither needs `node_modules` at run time and
neither needs a bundler.

| Export | File | Runtime | Transport |
| --- | --- | --- | --- |
| `@zenwave360/lsp-js/node` | `dist/node/zenwave-lsp-server.js` | Node child process (CommonJS, Node 18+) | child-process IPC |
| `@zenwave360/lsp-js/worker` | `dist/browser/zenwave-lsp-worker.js` | browser Web Worker (classic script) | `postMessage` |

The worker bundle uses no Node API. The build fails if one reaches it.

## Desktop: Node child process over IPC

```ts
import { LanguageClient, TransportKind } from 'vscode-languageclient/node';

const module = require.resolve('@zenwave360/lsp-js/node'); // or a path inside your extension
const client = new LanguageClient('zenwave', 'ZenWave', {
  run: { module, transport: TransportKind.ipc },
  debug: { module, transport: TransportKind.ipc },
}, clientOptions);
```

The server uses IPC when it is forked without transport arguments. It also honours `--node-ipc`,
`--stdio`, `--socket=<port>` and `--pipe=<name>`.

## Browser: Web Worker

```ts
import { LanguageClient } from 'vscode-languageclient/browser';

const worker = new Worker(workerUrl); // URL of dist/browser/zenwave-lsp-worker.js
const client = new LanguageClient('zenwave', 'ZenWave', clientOptions, worker);
```

The worker connects with `BrowserMessageReader(self)` and `BrowserMessageWriter(self)`, so the client
talks to it through the `Worker` object. In the browser there is no filesystem. Documents the client
opens arrive through `textDocument/didOpen`, and other content can only be reached over HTTP.

## Capabilities

`initialize` returns the standard capabilities the language modules support: incremental text sync,
hover, definition, references, document symbols and formatting. `capabilities.experimental` also carries:

- `moduleSelectors`: `{ languageId, extensions }[]`, one entry per language module;
- `customRequests`: `string[]`, the `zenwave/*` requests this server answers. The list is built from the
  server's handler registration, so a client can rely on it. A request that is not listed is answered
  with JSON-RPC `-32601`. lsp-jvm additionally exposes workspace concept and status requests.
- `previewModes`: `true` when `zenwave/preview` accepts its additive `mode` parameter and grouped diagram representations.
- `organizeModes`: `true` when `zenwave/organizeZflServices` accepts `mode` (`full`, the default, or `additive`).
- `savedPositions`: `true` when `zenwave/eventFlowViews` accepts `positions` and answers `savedPositions`.
- `flowVariants`: `true` when `zenwave/eventFlowViews` accepts its optional `variant` parameter and returns variants.
- `flowLanes`: `string[]`, the `lanes` values `zenwave/eventFlowViews` accepts (`none`, `systems`, `services`).

## Custom requests

| Method | Params | Result |
| --- | --- | --- |
| `zenwave/hierarchy` | `{ uri }` | hierarchy nodes `{ id, label, kind, language, sourceUri, sourceRange, children, relatedResources, uiHints, viewNodeIds, version?, address?, disabledReason? }[]` |
| `zenwave/forwardReferences`, `zenwave/reverseReferences` | `{ uri, semanticId }` | navigation targets |
| `zenwave/organizeZflServices` | `{ uri, mode?: "full" \| "additive" }` | the reorganised ZFL text, or `null` |
| `zenwave/eventFlowViews` | `{ textDocument: { uri }, variant?: string, positions?: { [nodeId]: { x, y } }, lanes?: "none" \| "systems" \| "services" }` | `{ flowGraph, serviceGraph, variants: [{ id, title }], savedPositions?, lanes? }`: dsl-kotlin's laid-out flow and full service view models, each with its `schema` (`zfl.eventflow.view@1`, `zfl.services.view@1`); `variant` selects the flow graph only. `positions` (full diagram only; ignored with `variant`) replaces automatic layout when every node has a finite position, and then `savedPositions` is `{ applied: true }`; otherwise the layout is automatic and it is `{ applied: false, reason: "missing-nodes" \| "invalid", missing: [nodeId] }`. A non-object `positions` is `-32602`. `lanes` (absent is `none`) draws the flow graph, variants included, in full-width bands: `flowGraph.lanes` is `{ id, kind: "system" \| "service", label, system, x, y, width, height, order }[]` and each node has `lane` (a band id); the effective value is echoed as `lanes` when the request named it, and a value other than the three, or a non-string, is `-32602`. With `systems` or `services` the layout is always automatic: `positions` are not used and `savedPositions` is `{ applied: false, reason: "lanes", missing: [] }` |
| `zenwave/preview` | `{ textDocument: { uri }, mode?: "docs" \| "diagrams", sequenceRenderMode?: "SEPARATE_VARIANTS" \| "ALT_BLOCKS" \| "AUTO" }` | `{ representations: { id, title, format: "MARKDOWN" \| "MERMAID" \| "HTML", content, group? }[], defaultRepresentationId }` |
| `zenwave/symbolAt` | `{ textDocument: { uri }, position: { line, character } }` | `{ uri, semanticId, range? }`, the input of the two reference requests, or `null` when nothing is declared or referenced there |
| `zenwave/indexStatus` | none | `{ state: "idle" \| "indexing" \| "ready", files, candidates, partial, skipped }`: the background reference index (NAV-R20). After `initialize` with workspace folders the server indexes their local `zdl`, `zfl`, `zw`, OpenAPI, AsyncAPI and Avro files, open documents first and in slices of 4 ms, skipping dot-directories, `node_modules`, `target` and `build`; `textDocument/references` and `zenwave/reverseReferences` then include uses in closed files. `skipped` counts candidates left out because they are too long, cannot be read or could not be processed. `partial` is `true` while files beyond the first 500 are not indexed, and when a candidate could not be read or processed (a file skipped only for its size does not make it partial); those are indexed when opened or referenced. A closed document keeps its references; created, changed and deleted files are followed through `workspace/didChangeWatchedFiles`, which the server registers for when the client supports dynamic registration |
| `zenwave/flowExploration` | `{ textDocument: { uri }, flow?: string, semantics?: { [switch]: string \| number \| boolean }, checks?: string[] }` | The exploration of a flow of an open ZFL as the JSON of FX-R7: `{ flow, view?, members, semantics, result: "explored" \| "ok" \| "violations" \| "incomplete", notes?, starts: [{ start, line?, result, checks, incomplete?, summary, findings: [{ check, message, subject?, system?, range?: { line }, trace?: [{ state, kind, command?, timer?, line?, emits, diff, assumed?, outcomes?, noop?: { reason?, condition?, line? }, reads?, join?, flowNodes, flowEdges }], story: { what, how, expected } }], atRest }], findings? }` (FX-R7, FX-R15, FX-R19). `flow` is needed when the document has several. `semantics` changes switches of the explorer from their defaults by name and spec value (`delivery: "atLeastOnce"`, `retryBound: 3`, `unlessRace: true`, `ruleChoice: "perStep"`, `crossContextRead: "stale"`, `joinOrdered: true`, `afterAsyncCall: "sameStep"`; a switch the spec fixes, such as `asyncCall`, is `-32602`); `result.semantics` lists the ones that differ. `checks` limits the checks to run (`E1` to `E8`; `[]` explores without checking). An unknown flow, switch, value or check, or a malformed param, is `-32602`; a document that is not open, not a ZFL, or has syntax errors is `-32803` (`data.kind` `documentNotFound`, `unsupportedDocument`, `documentUnreadable`). The ZDLs are those the flow's systems win (NAV-R9), from the editor when open and otherwise read |
| `zenwave/flowStateGraph` | `{ textDocument: { uri }, flow?: string, start?: string, semantics?: { [switch]: string \| number \| boolean }, checks?: string[] }` | The explored state graph of one start as the JSON of FX-R11: `{ flow, start, semantics, complete, cut, checks, members: [{ name, many, states }], nodes: [{ id, members, pending, pendingAsyncCalls?, timers, ends, atRest, expanded, verdict?, … }], edges: [{ from, to, kind, command \| timer, trigger?, line?, emits, assumed?, noop?, diff, flowNodes, flowEdges }] }` (FX-R17; the node carries all of its state); `cut` says the graph stopped at `stateCap`. `flow` is needed when the document has several flows, `start` when the flow has several starts. `semantics` and `checks` are those of `zenwave/flowExploration`; a request with the same document version, ZDLs, flow, semantics and checks as the last check reuses its exploration instead of exploring again. An unknown or missing `start` is `-32602`; other errors as `zenwave/flowExploration` |
| `zenwave/flowTrace` | `{ textDocument: { uri }, flow?: string, start?: string, finding?: { check: string, line: number, subject?: string }, stateId?: string, semantics?, checks? }` | `{ mermaid, start, trace }`: a Mermaid `sequenceDiagram` (FX-R12) and its steps (as the `trace` of FX-R7). With `finding` (a finding of the result of `zenwave/flowExploration`: its `check` and `range.line`, and `subject` when several share them) it is the finding's trace with the last step marked with the check; with `stateId` (a node of the state graph) it is the shortest trace to that state, unmarked. Exactly one of the two. `flow` is needed when the document has several flows, `start` when the flow has several starts. `semantics` and `checks` are those of `zenwave/flowExploration`; a request with the same document version, ZDLs, flow, semantics and checks as the last check reuses its exploration instead of exploring again. `-32602` for an unknown finding or state, a finding with no trace, both or neither given, or a malformed param |
| `textDocument/inlayHint` (standard LSP, `inlayHintProvider`) | `{ textDocument: { uri }, range }` | for a ZFL, `may fail: A, B` at the end of each `call … returns` line that is not async, the errors of the union its ZDL method declares (ZFL-X6), one hint per line: `[{ position, label, tooltip, paddingLeft }]` |
| `zenwave/flowWalk` | `{ textDocument: { uri }, flow?: string }` | The walk of a flow over the lifecycles of its view (FV-R4, FV-R5), for FV-R8 and FV-R9: `{ flow, variants: [{ variantId, title, failing, findings, boundReached }], endLines: [{ line, outcome, members: [{ member, expected, atRest, reachesExpected, failingVariants }] }] }`. `variantId` is the EF-R25 variant id of `zenwave/eventFlowViews`, `line` is 1-based, a finding is `{ check, severity, message, line, member, command, states }`. A flow without a view has no variants and no end lines. `flow` is needed when the document has several flows; the ZDLs and the reuse of the last check are those of `zenwave/flowExploration`. `-32602` for an unknown flow or a malformed param |
| `zenwave/dossier` | `{ textDocument: { uri }, selection?, action?: { check: { id, checked } } \| { full: { id, full } } \| { preset }, title?: string, date?: string, versions?: { repository, tag?, commit?, uncommitted? }[], document?: boolean, candidates?: string[], since?: { label, files: { path, text }[], missing?: string[] } }` | The dossier of a `*.dossier.json` file (DOS-R24), which may not exist yet: `{ selection, outline: { parts, problems }, document?: { content, problems }, sources: { path, uri, kind }[] }`, the shapes of `dsl-docs`. `selection` is the one after `action`; the server keeps nothing. See below |
| `zenwave/navigationMap` | `{ textDocument: { uri }, candidates?: string[], only?: boolean }` | The navigation map (NAV-R13) of the event models in the folder of one of them, open or not: `{ graph, mermaid, problems: { file, message }[] }`. `graph` is `{ screens, actions, views, edges, unused, findings, files }`, the JSON of `dsl-eventmodeling`. See below |
| `zenwave/projectFiles` | `{ textDocument: { uri }, candidates?: string[] }` | The files that the `spec` block of a `docs/project.md` names (PS-R7), open or not: `{ hasSpec, title, summary, files: { kind, path, uri, title, from? }[], missing: { kind, path, line, tried }[], problems: { line, message }[] }`. `kind` is the key of the block, `path` is relative to the repository, and `from` is the place that has the file when it is not the repository |
| `zenwave/specTour` | `{ textDocument: { uri }, candidates?: string[], context?: boolean }` | The Spec Tour (WALK-R14) of a use case of a project, asked for with it or with a file of its tour: `{ project, folder, tour, sources: { path, uri }[], context?: { text, version } }`. `tour` is the `SpecTour` of `dsl-docs`, whose paths are those of `sources`; without files its `stories` are empty. `folder` is where its files are or go, and `context` is what the authors of a tour read |

Architecture manifests use `artifacts`, `docs`, and `consumers` grouping kinds; resource entries use the non-colliding
`artifact` or `doc` kind, with the manifest artifact type or docs key in `uiHints.type` or `uiHints.key`. Consumer entries
use `consumer`.

`zenwave/hierarchy` answers whether or not the document is open. An open document is answered from the
editor's content; any other document is read by the server: files through Node's `fs` (the Node entry point),
`http(s):` through `fetch` (both entry points). A document it cannot read fails with `-32803`
`documentNotFound`; the worker cannot read `file:` documents, nor schemes such as `vscode-vfs:`. A document no
module builds hierarchies for answers `[]`. In a ZFL hierarchy the systems, services and commands that the
annotated ZDL declares point at that ZDL (`sourceUri`/`sourceRange`), open or read, and list where the flow
refers to them as a `referenced-by` related resource. `viewNodeIds` names the ids of the nodes and service
groups of the same document's `zenwave/eventFlowViews` that stand for the node's concept (`command:createOrder`,
`event:OrderCreated`, `event:OrderCreated@Orders>OrderService`, `group:Orders>OrderService`, `policy:…`); it
is empty when the diagram has no counterpart.

`zenwave/organizeZflServices` defaults to `mode: "full"`, which rebuilds the systems block from the flows.
`mode: "additive"` adds what the flows use and removes nothing. A document the server cannot process answers
`null` in either mode.

`zenwave/preview` defaults to `mode: "docs"`, so it answers for ZDL (one `MARKDOWN` representation `domain`, "Domain model": the model's page with its
diagrams as `mermaid` fences), `.zw` (one `MARKDOWN` representation `configuration`, "Plugin configuration": the `config`
block and each plugin with what it is for and its resolved configuration; the document's language id is `zw`, or its
URI ends in `.zw`) and ZFL (a `flowchart`, then one `sequence:<outcome>:<index>` per end outcome; the first sequence is
the default). What a model wrote is escaped in the Markdown, so a `<script>` shows as text. `sequenceRenderMode`
defaults to `ALT_BLOCKS`. Null properties are omitted from every result, except in the `graph` of `zenwave/navigationMap`.

For a ZDL, `mode: "diagrams"` returns only individual `MERMAID` diagrams. Every representation has a `group` of
`Services`, `Aggregates`, `State Machines`, `Events`, `Commands` or `Unused entities and enums`; absent kinds have no representation.

### Event models

An open event model (EM-R12) gets diagnostics, and nothing else of this server: `source` is `zenwave`, `code` the rule and `data.format` the
format. It is a `*.em.yaml`, `*.em.yml`, `*.mmd`, `*.mermaid` or `*.md` file, whatever the language id; the last three only when their text
has an `eventmodeling` diagram, in Markdown in a `mermaid` fence. One without it gets no notification, so a client can send every Markdown.
It is checked against the open ZDLs and ZFLs and those on disk in the workspace folders, but for hidden and generated folders that it is not
in; a file outside every workspace folder also against those of its repository, or of its own folder when it is in none (the first 2000
folders). Open files elsewhere do not count; `untitled:` ones named `*.zdl` or `*.zfl` do. The check runs
again when it, a ZDL or a ZFL changes, in the editor or, through `workspace/didChangeWatchedFiles`, on disk. In the worker only open
documents count. Where the server cannot list every folder (the worker, a virtual file system, the limit of folders), a file it lacks may
exist: there is no `em.module-missing`, `em.event-not-emitted` nor `em.belongs-in-zfl`.

An open local ZDL also gets `nav.destination-conflict` (NAV-R17), `source` `zenwave`, at the name of a command after which an event model
goes to another screen, with the place in the event model as `relatedInformation`. It comes after the ZDL's own diagnostics, from the
event models of each folder of the workspace that uses the ZDL, and is checked again when one of them, a ZDL or a ZFL changes, open or on
disk. Where the server cannot list every folder there is none. While the ZDL has a syntax error, what was found stays. When there is a
correction, `textDocument/codeAction` has it as a `quickfix`, not preferred as the event model may be the one to change, and only for the
text that it was worked out for.

### Dossier

Without `selection`, `zenwave/dossier` uses the text of the dossier file, open or on disk, and the default one when the file does not
exist or is empty. `document: false` skips the Markdown. The server finds the files (DOS-R23): in the workspace folder that holds the
dossier file every `.zfl`, the `.md` of a `use-cases/` folder beside a folder with a `.zfl`, every `GLOSSARY.md` and `docs/adr/*.md`,
skipping dot-directories, `node_modules`, `target`, `build` and `dist`; the ZDLs that the flows and the use cases name, also outside
that folder; and `selection.files`. A document open in the editor goes before the file, and counts as found when it was never saved.
Only `.zfl`, `.zdl` and `.md` files are read. A link to a folder is not followed.

At most 2000 folders are looked at and 500 files read, and as many of `since`; past any, `outline.problems` says so. The files of
`selection.files` are read first, then the use cases and what they link, each flow with its models, the glossary and the ADRs. A dossier file outside every workspace
folder has only the files of its own folder, without the folders inside it, the `.md` of the `use-cases/` beside that folder when it has a
`.zfl`, what they name, and `selection.files`. Where the file system does not tell `A` from `a`, a file has the path it has on disk,
whatever its links say.

`path` is relative to the folder of the dossier file, with `/`, and starts the ids of the elements: `business-flows/buy.zfl#BuyFlow`.

The marks of the selection (`new`, `byHand` and `stale` of an item, `ordered`) are written by the server; send them back as they came.
Leave `new` out of the file when saving it: from then on nothing is new.

The worker, and any scheme but `file:`, has no folders to list and no files to read: there a dossier has the documents that are open,
and `outline.problems` says so. A client that looks for the files itself opens them and sends their URIs in `candidates`, which are
taken instead of listing the folders.

`since: { label, files: [{ path, text }], missing?: [path] }` is another version to compare with (DOS-R14): the text that the use cases,
flows and ZDLs of the dossier had then, by the `path` they have in `sources`, or would have had when they were deleted since. A present
file that is in neither `files` nor `missing` is new. `missing` are those whose old text is not known, as in a repository without that
tag. The document then starts with what changed, and the nodes of the outline have `change`: `NEW` or `CHANGED`. The server reads no
git and keeps nothing: the client sends `since` in each request.

Malformed params, a `selection` that cannot be read included, are `-32602` with the reason. A dossier file that cannot be read is
`-32803` `documentUnreadable`, and one with another extension `unsupportedDocument`.

### Navigation map

`zenwave/navigationMap` has the event models directly in the folder of `textDocument.uri`, not in its subfolders, with
the ZDLs and ZFLs of the diagnostics above. The text of an open document goes before the one on disk, and an open one that was never saved
counts. Every `file` in the answer is a URI: a `file:` one as `file:///c:/my%20shop/order.md`, whatever the spelling of the client, and any
other as the client sent it. In the graph lines and columns are 1-based, and what is not known is `null`, never left out. Columns count code points, not the
UTF-16 units of LSP: a client converts them with the text of the line before it goes to a place.

`problems` has the files that could not be read, whole or in part, ZDLs and ZFLs with syntax errors too; the others still give a map. When the folder cannot
be listed and there are no `candidates`, it has the folder. As for a dossier, a web client looks for the files itself, opens them and sends
their URIs in `candidates` (event models, ZDLs and ZFLs), which go instead of listing the folders.

The ZDLs and ZFLs are kept between requests while an event model or a ZDL is open or, for a
folder of the workspace, the client watches files for the server. The event models of
the folder are listed and read each time, so the client only has to ask again when one changes. Malformed params are `-32602`. The map
is of the folder: when the document was deleted or has no event model any more, the others still give it. Only when none is left is it
`-32803`: `documentNotFound` when the document does not exist, else `unsupportedDocument`, as for one whose name is not of an event model.

### Plugin catalogue

The `.zw` page describes each plugin (what it is for, what its options mean) from a plugin catalogue, the JSON
the ZenWave SDK reports for `-h json`, in the shape of the VS Code extension's `sdk-plugin-catalogue.json`
(`{ source, version, plugins: [...] }`; fields the server does not know are ignored). The server ships its own copy,
embedded in the bundle, so it works with no file read (the Web Worker too), and uses the last valid catalogue a
client sent. The copy is generated by `scripts/generate-plugin-catalogue.mjs` from a named SDK build (its
`source`/`version`, today `ZenWave SDK 2.8.0-SNAPSHOT`) and parsed the first time a `.zw` is previewed.

- At initialisation: `initializationOptions.pluginCatalogue`, the catalogue as a JSON object.
- At any time: the notification `zenwave/pluginCatalogue` with params `{ catalogue: <JSON object> }`. It is advertised
  in `capabilities.experimental.customNotifications` (`["zenwave/pluginCatalogue"]`), beside `customRequests`.

The next `zenwave/preview` uses it (previews are not cached). A plugin that is not in the catalogue still shows its
name and resolved configuration, without a description. A catalogue that is not an object, is not JSON or has no
`plugins` array is ignored, the previous one stays, and the server logs a warning with `window/logMessage`;
it never fails initialisation.

Both visualisation requests read open documents. When a document cannot answer they fail with JSON-RPC
`-32803` and `data.kind`: `documentUnreadable` (a syntax error; `data.diagnostics` holds LSP diagnostics),
`documentNotFound` (not open) or `unsupportedDocument` (a kind of document the request does not cover).
Malformed params fail with `-32602`. An empty model is a successful, empty result.

The worker bundle carries elkjs for the flow layout. elkjs' in-process layout worker script would take over
the Web Worker's `onmessage` when it detects a worker global; `build.mjs` disables that detection when bundling,
and the build fails if an elkjs upgrade changes it.

Initialization options take the form `{ zenwave: { projectManifestUri? }, pluginCatalogue? }`.

## Building

This package is built by the zenwave-lsp Gradle build (`./gradlew :lsp-js:lspJsBundle`, or
`:lsp-js:lspJsNpmPack` for a tarball in `build/npm`). `:lsp-js:check` runs both wire tests:
`nodeIpcTest` forks the Node entry point, and `jsBrowserTest` loads the worker in headless Chromium.

`npm/bench/flow-latency.mjs` measures, over the same IPC, how long a client waits for `zenwave/flowExploration`,
`zenwave/flowStateGraph`, `zenwave/eventFlowViews` and the diagnostics after an edit of a ZFL or of a ZDL it links:
`node npm/bench/flow-latency.mjs --fixture <folder with a ZFL and its ZDLs>`, on the assembled package.

See [npm publishing](../docs/npm-publishing.md) for snapshots and trusted publisher setup.
