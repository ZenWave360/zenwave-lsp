// zenwave-flow: a command line over the flow explorer for agents outside the editor (FX-R14).
//
// It forks the server of this package (zenwave-lsp-server.js, next to this file) and asks it the same three
// requests the editor does (zenwave/flowExploration, zenwave/flowStateGraph, zenwave/flowTrace), so the explorer
// is the one of lsp-core and nothing is re-implemented. The ZFL file is opened from disk; the ZDLs its `systems`
// link are resolved relative to it and read by the server.
import { fork } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { parseArgs } from 'node:util';
import { createMessageConnection, IPCMessageReader, IPCMessageWriter } from 'vscode-jsonrpc/node.js';

const EXIT_OK = 0;
const EXIT_VIOLATIONS = 1;
const EXIT_USAGE = 2;
const EXIT_INCOMPLETE = 3;
const EXIT_FAILED = 4;

const USAGE = `Usage:
  zenwave-flow explore <file.zfl> [--flow F] [--start X] [--semantics k=v ...] [--checks E1,E3] [--json]
  zenwave-flow graph   <file.zfl> --start X [--flow F] [--semantics k=v ...] [--checks E1,E3]
  zenwave-flow trace   <file.zfl> (--finding CHECK:LINE[:SUBJECT] | --state ID) [--flow F] [--start X]
                       [--semantics k=v ...] [--checks E1,E3] [--json]

explore  prints the result of the exploration (a summary and the findings with their traces); --json prints the
         full JSON of zenwave/flowExploration. --start keeps one start of the result.
graph    prints the JSON of the explored state graph of one start (--start is required when the flow has several).
trace    prints the trace as a Mermaid sequence diagram; --json prints { mermaid, start, trace }. --finding is the
         check, the line of the finding and, when two findings of a check share a line, its subject (E3:351:Payment).

--semantics switches the semantics (delivery=atLeastOnce, rowChaining=steps|alternatives|chained, callDepth=4, ...); repeat it for several.
--checks limits the checks to run; absent runs E1 to E8, an empty value runs none.

Exit codes: 0 ok, 1 violations found, 2 usage error, 3 incomplete exploration, 4 failure (unreadable file, errors in
the document, unknown flow, switch or check).`;

class UsageError extends Error {}
class Failure extends Error {}

function parse(argv) {
  return parseArgs({
    args: argv,
    allowPositionals: true,
    options: {
      flow: { type: 'string' },
      start: { type: 'string' },
      semantics: { type: 'string', multiple: true },
      checks: { type: 'string' },
      finding: { type: 'string' },
      state: { type: 'string' },
      json: { type: 'boolean' },
      help: { type: 'boolean', short: 'h' },
    },
  });
}

function semanticsOf(entries) {
  if (!entries?.length) return undefined;
  const semantics = {};
  for (const entry of entries.flatMap((e) => e.split(','))) {
    const at = entry.indexOf('=');
    if (at <= 0 || at === entry.length - 1) throw new UsageError(`--semantics expects name=value, got "${entry}"`);
    const name = entry.slice(0, at).trim();
    const value = entry.slice(at + 1).trim();
    if (name === '' || value === '') throw new UsageError(`--semantics expects name=value, got "${entry}"`);
    semantics[name] = value;
  }
  return semantics;
}

function findingOf(text) {
  const match = /^(E\d+):(\d+)(?::(.+))?$/.exec(text);
  if (!match) throw new UsageError(`--finding expects CHECK:LINE[:SUBJECT], like E3:351, got "${text}"`);
  return { check: match[1], line: Number(match[2]), ...(match[3] === undefined ? {} : { subject: match[3] }) };
}

function startServer() {
  const serverPath = join(__dirname, 'zenwave-lsp-server.js');
  const child = fork(serverPath, ['--node-ipc'], { stdio: ['ignore', 'ignore', 'pipe', 'ipc'] });
  let stderr = '';
  child.stderr.on('data', (chunk) => { stderr += chunk; });
  const connection = createMessageConnection(new IPCMessageReader(child), new IPCMessageWriter(child));
  connection.onNotification(() => {});
  connection.onRequest(() => null);
  connection.listen();
  // The server ending (or failing to start) rejects every request in flight and the ones to come.
  const gone = new Promise((_, reject) => {
    child.once('error', (error) => reject(new Failure(`the server failed: ${error.message}`)));
    child.once('exit', (code, signal) => reject(new Failure(`the server exited (${signal ?? `code ${code}`}) before answering`)));
  });
  gone.catch(() => {});
  return { child, connection, gone, stderr: () => stderr };
}

function timeoutMs() {
  const value = Number(process.env.ZENWAVE_FLOW_TIMEOUT_MS ?? 120_000);
  return Number.isFinite(value) && value > 0 ? value : 120_000;
}

// A request bounded by the time limit and by the server's exit; the one that comes first settles it.
function bounded(server, what, promise) {
  let timer;
  const timeout = new Promise((_, reject) => {
    timer = setTimeout(() => reject(new Failure(`${what} timed out after ${timeoutMs()} ms`)), timeoutMs());
  });
  return Promise.race([promise, server.gone, timeout]).finally(() => clearTimeout(timer));
}

function describe(error, stderr) {
  const diagnostics = Array.isArray(error?.data?.diagnostics)
    ? error.data.diagnostics
        .filter((d) => d.severity === 1)
        .map((d) => `\n  line ${d.range.start.line + 1}: ${d.message}`)
        .join('')
    : '';
  return `${error?.message ?? String(error)}${diagnostics}${stderr ? `\n${stderr.trim()}` : ''}`;
}

async function withServer(file, action) {
  const path = resolve(file);
  let text;
  try {
    text = readFileSync(path, 'utf8');
  } catch (error) {
    throw new Failure(`cannot read ${file}: ${error.message}`);
  }
  const uri = pathToFileURL(path).href;
  const server = startServer();
  try {
    const request = (method, params) => bounded(server, method, server.connection.sendRequest(method, params));
    await request('initialize', {
      processId: process.pid,
      rootUri: pathToFileURL(dirname(path)).href,
      capabilities: {},
      initializationOptions: { zenwave: { projectManifestUri: pathToFileURL(join(dirname(path), 'zenwave-architecture.yml')).href } },
    });
    await server.connection.sendNotification('initialized', {});
    await server.connection.sendNotification('textDocument/didOpen', { textDocument: { uri, languageId: 'zfl', version: 1, text } });
    return await action({ sendRequest: request }, uri);
  } catch (error) {
    if (error instanceof Failure || error instanceof UsageError) throw error;
    throw new Failure(describe(error, server.stderr()));
  } finally {
    try { server.connection.dispose(); } catch { /* already closed */ }
    const closed = new Promise((done) => (server.child.exitCode !== null || server.child.signalCode !== null ? done() : server.child.once('close', done)));
    server.child.kill();
    await Promise.race([closed, new Promise((done) => setTimeout(done, 5_000).unref())]);
  }
}

function baseParams(uri, values) {
  const semantics = semanticsOf(values.semantics);
  return {
    textDocument: { uri },
    ...(values.flow === undefined ? {} : { flow: values.flow }),
    ...(semantics === undefined ? {} : { semantics }),
    ...(values.checks === undefined ? {} : { checks: values.checks === '' ? [] : values.checks.split(',').map((c) => c.trim()) }),
  };
}

function exitFor(result) {
  if (result === 'violations') return EXIT_VIOLATIONS;
  if (result === 'incomplete') return EXIT_INCOMPLETE;
  return EXIT_OK;
}

// The result of an exploration restricted to the given starts, in the order the explorer uses (spec:dsl-kotlin/flow-explorer#fx-r7):
// incomplete if any start is, else violations if any start or the flow has a finding, else ok, or explored when no check ran.
function resultOf(exploration, starts) {
  if (starts.length === 0) return exploration.result;
  const results = starts.map((s) => s.result);
  if (results.includes('incomplete')) return 'incomplete';
  if ((exploration.findings ?? []).length > 0 || starts.some((s) => (s.findings ?? []).length > 0) || results.includes('violations')) return 'violations';
  return results.every((r) => r === 'ok') ? 'ok' : 'explored';
}

function writeJson(value) {
  process.stdout.write(`${JSON.stringify(value, null, 2)}\n`);
}

function stepText(step) {
  const name = step.timer !== undefined ? `${step.timer} (timer)`
    : step.kind === 'continuation' ? `continuation of ${step.command ?? step.trigger ?? '?'}`
    : (step.command ?? step.trigger ?? step.kind ?? 'step');
  const diff = Object.entries(step.diff ?? {}).map(([member, change]) => `${member}: ${change}`).join(', ');
  const emits = step.emits?.length ? ` emits ${step.emits.join(', ')}` : '';
  return `${name}${step.line === undefined ? '' : ` (line ${step.line})`}${diff ? ` -> ${diff}` : ''}${emits}`;
}

function findingLines(finding, indent) {
  const id = `${finding.check}:${finding.range?.line ?? '?'}${finding.subject ? `:${finding.subject}` : ''}`;
  return [
    `${indent}${id} ${finding.message}`,
    ...(finding.trace ?? []).map((step, index) => `${indent}  ${index + 1}. ${stepText(step)}`),
  ];
}

function summaryText(exploration) {
  const lines = [`flow ${exploration.flow}: ${exploration.result}`];
  const switches = Object.entries(exploration.semantics ?? {}).map(([k, v]) => `${k}=${v}`).join(' ');
  if (switches) lines.push(`semantics: ${switches}`);
  for (const note of exploration.notes ?? []) lines.push(`note: ${typeof note === 'string' ? note : JSON.stringify(note)}`);
  for (const finding of exploration.findings ?? []) lines.push(...findingLines(finding, ''));
  for (const start of exploration.starts ?? []) {
    const s = start.summary ?? {};
    lines.push(`start ${start.start}: ${start.result ?? ''} states=${s.states ?? '?'} transitions=${s.transitions ?? '?'} atRest=${s.atRest ?? '?'} bad=${s.bad ?? '?'}`);
    for (const finding of start.findings ?? []) lines.push(...findingLines(finding, '  '));
  }
  return `${lines.join('\n')}\n`;
}

async function explore(file, values) {
  return withServer(file, async (connection, uri) => {
    const exploration = await connection.sendRequest('zenwave/flowExploration', baseParams(uri, values));
    if (values.start !== undefined) {
      exploration.starts = (exploration.starts ?? []).filter((s) => s.start === values.start);
      if (exploration.starts.length === 0) throw new UsageError(`flow ${exploration.flow} has no start ${values.start}`);
      exploration.result = resultOf(exploration, exploration.starts);
    }
    if (values.json) writeJson(exploration); else process.stdout.write(summaryText(exploration));
    return exitFor(exploration.result);
  });
}

async function graph(file, values) {
  return withServer(file, async (connection, uri) => {
    const start = values.start === undefined ? {} : { start: values.start };
    writeJson(await connection.sendRequest('zenwave/flowStateGraph', { ...baseParams(uri, values), ...start }));
    const exploration = await connection.sendRequest('zenwave/flowExploration', baseParams(uri, values));
    const selected = values.start === undefined ? (exploration.starts ?? []) : (exploration.starts ?? []).filter((s) => s.start === values.start);
    return exitFor(resultOf(exploration, selected));
  });
}

async function trace(file, values) {
  if ((values.finding === undefined) === (values.state === undefined)) throw new UsageError('trace needs exactly one of --finding and --state');
  const finding = values.finding === undefined ? undefined : findingOf(values.finding);
  return withServer(file, async (connection, uri) => {
    const params = baseParams(uri, values);
    let start = values.start;
    let incomplete = false;
    if (finding !== undefined) {
      // flowTrace needs the start when the flow has several: the one whose exploration holds the finding.
      const exploration = await connection.sendRequest('zenwave/flowExploration', params);
      const holder = (exploration.starts ?? []).find((s) => (start === undefined || s.start === start) && (s.findings ?? []).some((f) =>
        f.check === finding.check && f.range?.line === finding.line && (finding.subject === undefined || f.subject === finding.subject)));
      if (holder === undefined) throw new UsageError(`no finding ${values.finding} in flow ${exploration.flow}`);
      start = holder.start;
      incomplete = holder.result === 'incomplete';
    }
    const result = await connection.sendRequest('zenwave/flowTrace', {
      ...params,
      ...(start === undefined ? {} : { start }),
      ...(finding === undefined ? { stateId: values.state } : { finding }),
    });
    if (values.json) writeJson(result); else process.stdout.write(`${result.mermaid.replace(/\n$/, '')}\n`);
    // A finding is a violation (3 when its start is incomplete); a state trace is an explanation and exits 0.
    if (finding === undefined) return EXIT_OK;
    return incomplete ? EXIT_INCOMPLETE : EXIT_VIOLATIONS;
  });
}

async function main(argv) {
  const [command, ...rest] = argv;
  if (command === undefined || command === '--help' || command === '-h' || command === 'help') {
    process.stdout.write(`${USAGE}\n`);
    return command === undefined ? EXIT_USAGE : EXIT_OK;
  }
  const { values, positionals } = parse(rest);
  if (values.help) {
    process.stdout.write(`${USAGE}\n`);
    return EXIT_OK;
  }
  const handlers = { explore, graph, trace };
  if (!(command in handlers)) throw new UsageError(`unknown command "${command}"`);
  if (positionals.length !== 1) throw new UsageError(`${command} takes one <file.zfl>`);
  return handlers[command](positionals[0], values);
}

main(process.argv.slice(2)).then(
  (code) => process.exit(code),
  (error) => {
    if (error instanceof UsageError || error?.code === 'ERR_PARSE_ARGS_UNKNOWN_OPTION') {
      process.stderr.write(`zenwave-flow: ${error.message}\n\n${USAGE}\n`);
      process.exit(EXIT_USAGE);
    }
    process.stderr.write(`zenwave-flow: ${error?.message ?? String(error)}\n`);
    process.exit(EXIT_FAILED);
  },
);
