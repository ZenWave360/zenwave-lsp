// How long a client waits after one edit of a ZFL, or of a ZDL it links, over child-process IPC: from the edit to the diagnostics and
// to the last of zenwave/flowExploration, zenwave/flowStateGraph and zenwave/eventFlowViews, asked one after the other as VS Code's
// state graph panel does. Not a test: run it by hand on the assembled package (./gradlew :lsp-js:lspJsBundle).
//
//   node bench/flow-latency.mjs --fixture <folder with a ZFL and its ZDLs> [--flow <file.zfl>] [--rounds 5] [--burst 1]
//        [--pause 300] [--package ../build/npm-package] [--editor] [--overlap] [--dump <folder>] [--cpu-prof <folder>]
//
// --pause is how long the client waits after the edit before it asks, as VS Code does; it is part of the times. --editor also asks
// what an editor asks after each edit (documentSymbol, inlayHint, zenwave/hierarchy). --burst sends that many edits in a row before
// asking. --overlap edits again half a second after the answers, while the diagnostics are worked out. --dump writes the answers, to
// compare two builds byte by byte. --cpu-prof writes a V8 profile of the server.
import { fork } from 'node:child_process';
import { mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { basename, dirname, join, resolve } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { parseArgs } from 'node:util';
import { createMessageConnection, IPCMessageReader, IPCMessageWriter } from 'vscode-jsonrpc/node.js';

const here = dirname(fileURLToPath(import.meta.url));
const { values: options } = parseArgs({
  options: {
    fixture: { type: 'string' },
    flow: { type: 'string', default: 'place-order-flow.experimental.zfl' },
    rounds: { type: 'string', default: '5' },
    pause: { type: 'string', default: '300' },
    burst: { type: 'string', default: '1' },
    package: { type: 'string', default: resolve(here, '../../build/npm-package') },
    editor: { type: 'boolean', default: false },
    overlap: { type: 'boolean', default: false },
    dump: { type: 'string' },
    'cpu-prof': { type: 'string' },
  },
});
if (!options.fixture) throw new Error('--fixture names the folder with the ZFL and its ZDLs');

// A copy with the ZDLs next to the flow, so that nothing outside it is read and its answers do not depend on where the fixture is.
const folder = mkdtempSync(join(tmpdir(), 'zw-latency-'));
for (const file of readdirSync(options.fixture).filter((name) => /\.(zfl|zdl)$/.test(name))) {
  const text = readFileSync(join(options.fixture, file), 'utf8');
  if (file.endsWith('.zdl') || file === options.flow) {
    writeFileSync(join(folder, file), text.replace(/@zdl\("[^"]*?([^"/]+\.zdl)"\)/g, '@zdl("$1")'));
  }
}
const flowText = readFileSync(join(folder, options.flow), 'utf8');
const zdlFile = /@zdl\("([^"]+)"\)/.exec(flowText)[1];
const zdlText = readFileSync(join(folder, zdlFile), 'utf8');
const uriOf = (file) => pathToFileURL(join(folder, file)).href;
const flowUri = uriOf(options.flow);
const zdlUri = uriOf(zdlFile);

const packageJson = JSON.parse(readFileSync(join(options.package, 'package.json'), 'utf8'));
const child = fork(join(options.package, packageJson.exports['./node']), [], {
  stdio: ['ignore', 'ignore', 'inherit', 'ipc'],
  execArgv: options['cpu-prof'] ? ['--cpu-prof', `--cpu-prof-dir=${resolve(options['cpu-prof'])}`] : [],
});
const connection = createMessageConnection(new IPCMessageReader(child), new IPCMessageWriter(child));
const published = [];
let onPublished = () => {};
connection.onNotification('textDocument/publishDiagnostics', (params) => {
  if (params.uri !== flowUri) return;
  published.push({ at: performance.now(), diagnostics: params.diagnostics });
  onPublished();
});
connection.listen();

const explored = (diagnostics) => diagnostics.some((it) => String(it.code).startsWith('zfl.'));
/**
 * The first diagnostics after `since` that carry what the linked ZDLs say now. Those published at once with each of the `edits` of
 * the flow do not count: what they say of the ZDLs is from before.
 */
async function linkedDiagnostics(since, edits) {
  for (;;) {
    const found = published.filter((it) => it.at > since).slice(edits).find((it) => explored(it.diagnostics));
    if (found) return found;
    await new Promise((done) => { onPublished = done; });
  }
}

let version = 1;
let edits = 0;
async function measure(label, edit, flowEdits = 0) {
  const textDocument = { uri: flowUri };
  const start = performance.now();
  await edit();
  const linked = linkedDiagnostics(start, flowEdits);
  await new Promise((done) => setTimeout(done, Number(options.pause)));
  const editor = options.editor
    ? ['textDocument/documentSymbol', 'textDocument/inlayHint', 'zenwave/hierarchy'].map((method) =>
      connection.sendRequest(method, { uri: flowUri, textDocument, range: { start: { line: 0, character: 0 }, end: { line: 100000, character: 0 } } }))
    : [];
  const row = { label };
  const answers = {};
  let previous = start;
  for (const method of ['flowExploration', 'flowStateGraph', 'eventFlowViews']) {
    answers[method] = await connection.sendRequest(`zenwave/${method}`, { textDocument });
    const now = performance.now();
    row[method] = now - previous;
    previous = now;
  }
  row.answers = previous - start;
  if (options.overlap) {
    await new Promise((done) => setTimeout(done, 500));
    return row;
  }
  const diagnostics = await linked;
  row.diagnostics = diagnostics.at - start;
  await Promise.all(editor);
  row.total = Math.max(performance.now(), diagnostics.at) - start;
  if (options.dump) {
    mkdirSync(options.dump, { recursive: true });
    const stable = (value) => JSON.stringify(value).replaceAll(basename(folder), 'FOLDER');
    for (const [name, value] of Object.entries({ ...answers, diagnostics: diagnostics.diagnostics })) {
      writeFileSync(join(options.dump, `${label.replace(/\W+/g, '-')}.${name}.json`), stable(value));
    }
  }
  row.states = answers.flowStateGraph.nodes.length;
  row.graphKb = Math.round(JSON.stringify(answers.flowStateGraph).length / 1024);
  return row;
}

const change = (uri, text) => connection.sendNotification('textDocument/didChange', {
  textDocument: { uri, version: ++version }, contentChanges: [{ text }],
});
const open = (uri, languageId, text) => connection.sendNotification('textDocument/didOpen', { textDocument: { uri, languageId, version: 1, text } });
const burst = (uri, text) => async () => {
  for (let i = 0; i < Number(options.burst); i++) await change(uri, `${text}\n// edit ${++edits}\n`);
};

const rows = [];
try {
  await connection.sendRequest('initialize', { processId: process.pid, rootUri: null, workspaceFolders: null, capabilities: {} });
  await connection.sendNotification('initialized', {});
  await connection.sendRequest('zenwave/workspaceStatus', {}); // the process is up: its start is not what is measured
  rows.push(await measure('open (cold)', () => open(flowUri, 'zfl', flowText)));
  for (let i = 1; i <= Number(options.rounds); i++) rows.push(await measure(`edit ZFL ${i}`, burst(flowUri, flowText), Number(options.burst)));
  await open(zdlUri, 'zdl', zdlText);
  await new Promise((done) => setTimeout(done, 1000));
  for (let i = 1; i <= Number(options.rounds); i++) rows.push(await measure(`edit ZDL ${i}`, burst(zdlUri, zdlText)));
  await connection.sendRequest('shutdown');
  const exited = new Promise((done) => child.once('exit', done));
  await connection.sendNotification('exit');
  await exited;
} finally {
  connection.dispose();
  child.kill();
  rmSync(folder, { recursive: true, force: true });
}
console.table(rows.map(({ label, ...row }) => ({
  label, ...Object.fromEntries(Object.entries(row).map(([key, value]) => [key, Math.round(value)])),
})));
