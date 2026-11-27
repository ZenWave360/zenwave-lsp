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

--semantics switches the semantics (delivery=atLeastOnce, callDepth=4, ...); repeat it for several.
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
    semantics[entry.slice(0, at).trim()] = entry.slice(at + 1).trim();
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
  return { child, connection, stderr: () => stderr };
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
    await server.connection.sendRequest('initialize', {
      processId: process.pid,
      rootUri: pathToFileURL(dirname(path)).href,
      capabilities: {},
      initializationOptions: { zenwave: { projectManifestUri: pathToFileURL(join(dirname(path), 'zenwave-architecture.yml')).href } },
    });
    await server.connection.sendNotification('initialized', {});
    await server.connection.sendNotification('textDocument/didOpen', { textDocument: { uri, languageId: 'zfl', version: 1, text } });
    return await action(server.connection, uri);
  } catch (error) {
    if (error instanceof Failure || error instanceof UsageError) throw error;
    throw new Failure(describe(error, server.stderr()));
  } finally {
    try { server.connection.dispose(); } catch { /* already closed */ }
    server.child.kill();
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

function writeJson(value) {
  process.stdout.write(`${JSON.stringify(value, null, 2)}\n`);
}

function stepText(step) {
  const name = step.timer !== undefined ? `${step.timer} (timer)` : (step.command ?? step.trigger ?? step.kind ?? 'step');
  const diff = Object.entries(step.diff ?? {}).map(([member, change]) => `${member}: ${change}`).join(', ');
  const emits = step.emits?.length ? ` emits ${step.emits.join(', ')}` : '';
  return `${name}${step.line === undefined ? '' : ` (line ${step.line})`}${diff ? ` -> ${diff}` : ''}${emits}`;
}

function summaryText(exploration) {
  const lines = [`flow ${exploration.flow}: ${exploration.result}`];
  const switches = Object.entries(exploration.semantics ?? {}).map(([k, v]) => `${k}=${v}`).join(' ');
  if (switches) lines.push(`semantics: ${switches}`);
  for (const note of exploration.notes ?? []) lines.push(`note: ${typeof note === 'string' ? note : JSON.stringify(note)}`);
  for (const start of exploration.starts ?? []) {
    const s = start.summary ?? {};
    lines.push(`start ${start.start}: ${start.result ?? ''} states=${s.states ?? '?'} transitions=${s.transitions ?? '?'} atRest=${s.atRest ?? '?'} bad=${s.bad ?? '?'}`);
    for (const finding of start.findings ?? []) {
      const id = `${finding.check}:${finding.range?.line ?? '?'}${finding.subject ? `:${finding.subject}` : ''}`;
      lines.push(`  ${id} ${finding.message}`);
      (finding.trace ?? []).forEach((step, index) => lines.push(`    ${index + 1}. ${stepText(step)}`));
    }
  }
  return `${lines.join('\n')}\n`;
}

async function explore(file, values) {
  return withServer(file, async (connection, uri) => {
    const exploration = await connection.sendRequest('zenwave/flowExploration', baseParams(uri, values));
    if (values.start !== undefined) {
      exploration.starts = (exploration.starts ?? []).filter((s) => s.start === values.start);
      if (exploration.starts.length === 0) throw new UsageError(`flow ${exploration.flow} has no start ${values.start}`);
      if (exploration.findings) exploration.findings = exploration.starts.flatMap((s) => s.findings ?? []);
    }
    if (values.json) writeJson(exploration); else process.stdout.write(summaryText(exploration));
    return exitFor(exploration.result);
  });
}

async function graph(file, values) {
  return withServer(file, async (connection, uri) => {
    const start = values.start === undefined ? {} : { start: values.start };
    writeJson(await connection.sendRequest('zenwave/flowStateGraph', { ...baseParams(uri, values), ...start }));
    return EXIT_OK;
  });
}

async function trace(file, values) {
  if ((values.finding === undefined) === (values.state === undefined)) throw new UsageError('trace needs exactly one of --finding and --state');
  const finding = values.finding === undefined ? undefined : findingOf(values.finding);
  return withServer(file, async (connection, uri) => {
    const params = baseParams(uri, values);
    let start = values.start;
    if (finding !== undefined && start === undefined) {
      // flowTrace needs the start when the flow has several: the one whose exploration holds the finding.
      const exploration = await connection.sendRequest('zenwave/flowExploration', params);
      const holder = (exploration.starts ?? []).find((s) => (s.findings ?? []).some((f) =>
        f.check === finding.check && f.range?.line === finding.line && (finding.subject === undefined || f.subject === finding.subject)));
      if (holder === undefined) throw new UsageError(`no finding ${values.finding} in flow ${exploration.flow}`);
      start = holder.start;
    }
    const result = await connection.sendRequest('zenwave/flowTrace', {
      ...params,
      ...(start === undefined ? {} : { start }),
      ...(finding === undefined ? { stateId: values.state } : { finding }),
    });
    if (values.json) writeJson(result); else process.stdout.write(`${result.mermaid.replace(/\n$/, '')}\n`);
    return EXIT_OK;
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
