// Tests of the zenwave-flow command line of @zenwave360/lsp-js (FX-R14), run against the assembled package on the
// Arcadia place order flow (test/fixtures/arcadia, a copy; the ZDLs are resolved relative to the ZFL from disk).
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { describe, test } from 'node:test';

const packageDir = process.env.LSP_JS_PACKAGE_DIR;
assert.ok(packageDir, 'LSP_JS_PACKAGE_DIR names the assembled @zenwave360/lsp-js package');
const packageJson = JSON.parse(readFileSync(join(packageDir, 'package.json'), 'utf8'));
const cli = join(packageDir, packageJson.bin['zenwave-flow']);
const flow = new URL('./fixtures/arcadia/business-flows/place-order-flow.experimental.zfl', import.meta.url).pathname.replace(/^\/([A-Za-z]:)/, '$1');

function run(...args) {
  return runWith({}, ...args);
}

function runWith(env, ...args) {
  const done = spawnSync(process.execPath, [cli, ...args], { encoding: 'utf8', timeout: 120_000, maxBuffer: 256 * 1024 * 1024, env: { ...process.env, ...env } });
  return { status: done.status, stdout: done.stdout, stderr: done.stderr };
}

describe('zenwave-flow', { timeout: 300_000 }, () => {
  let exploration;

  test('the package declares the bin and the script is executable Node', () => {
    assert.equal(packageJson.bin['zenwave-flow'], './dist/node/zenwave-flow.js');
    assert.ok(readFileSync(cli, 'utf8').startsWith('#!/usr/bin/env node'));
  });

  test('explore --json prints the exploration and exits 1 on violations', () => {
    const done = run('explore', flow, '--json');
    assert.equal(done.stderr, '');
    exploration = JSON.parse(done.stdout);
    assert.equal(exploration.flow, 'PlaceOrderFlow');
    assert.ok(exploration.starts.length > 0);
    const expected = exploration.result === 'violations' ? 1 : exploration.result === 'incomplete' ? 3 : 0;
    assert.equal(done.status, expected, `result ${exploration.result}`);
  });

  test('explore prints a summary with finding ids and traces by default', () => {
    const done = run('explore', flow);
    assert.match(done.stdout, /^flow PlaceOrderFlow: /);
    assert.match(done.stdout, /start \w+: /);
  });

  test('--semantics reaches the explorer and --checks [] runs no check', () => {
    const switched = JSON.parse(run('explore', flow, '--json', '--semantics', 'chainedCall=sameStepExit').stdout);
    assert.equal(switched.semantics.chainedCall, 'sameStepExit');
    const none = run('explore', flow, '--json', '--checks', '');
    assert.equal(none.status === 1, false, 'no check, no violation');
  });

  test('rowChaining=steps shows the continuation of a chained row as its own step, alternatives does not (FX-G9)', () => {
    const kinds = (json) => json.starts.flatMap((s) => s.findings.flatMap((f) => (f.trace ?? []).map((t) => t.kind)));
    const steps = JSON.parse(run('explore', flow, '--json', '--semantics', 'rowChaining=steps').stdout);
    assert.ok(kinds(steps).includes('continuation'));
    const alternatives = JSON.parse(run('explore', flow, '--json', '--semantics', 'rowChaining=alternatives').stdout);
    assert.ok(!kinds(alternatives).includes('continuation'));
    const text = run('explore', flow, '--semantics', 'rowChaining=steps').stdout;
    assert.match(text, /continuation of \w+/);
  });

  test('graph prints the state graph of a start', () => {
    const start = exploration.starts[0].start;
    const done = run('graph', flow, '--start', start);
    const expected = exploration.starts[0].result === 'violations' || (exploration.findings ?? []).length ? 1 : exploration.starts[0].result === 'incomplete' ? 3 : 0;
    assert.equal(done.status, expected, done.stderr);
    const graph = JSON.parse(done.stdout);
    assert.equal(graph.start, start);
    assert.ok(graph.nodes.length > 1 && graph.edges.length > 0);
  });

  test('trace prints the Mermaid sequence of a finding, and of a state', () => {
    const start = exploration.starts.find((s) => s.findings?.length);
    assert.ok(start, 'the Arcadia flow has findings with a trace');
    const finding = start.findings[0];
    const id = `${finding.check}:${finding.range.line}${finding.subject ? `:${finding.subject}` : ''}`;
    const done = run('trace', flow, '--finding', id);
    assert.equal(done.status, start.result === 'incomplete' ? 3 : 1, done.stderr);
    assert.ok(done.stdout.startsWith('sequenceDiagram'), done.stdout);
    const json = JSON.parse(run('trace', flow, '--finding', id, '--json').stdout);
    assert.equal(json.start, start.start);
    assert.equal(json.trace.length, finding.trace.length);
  });

  test('trace --state explains a state of the graph', () => {
    const start = exploration.starts[0].start;
    const graph = JSON.parse(run('graph', flow, '--start', start).stdout);
    const node = graph.nodes.find((n) => n.id !== graph.nodes[0].id) ?? graph.nodes[0];
    const done = run('trace', flow, '--start', start, '--state', String(node.id));
    assert.equal(done.status, 0, done.stderr);
    assert.ok(done.stdout.startsWith('sequenceDiagram'), done.stdout);
  });

  test('--start recomputes the result and exit code from the selected start and flow-wide findings', () => {
    for (const start of exploration.starts) {
      const done = run('explore', flow, '--json', '--start', start.start);
      const selected = JSON.parse(done.stdout);
      assert.deepEqual(selected.starts.map((s) => s.start), [start.start]);
      assert.deepEqual(selected.findings ?? [], exploration.findings ?? []);
      const flowWide = (exploration.findings ?? []).length > 0;
      const expected = flowWide || start.result === 'violations' || (start.findings ?? []).length ? 1 : start.result === 'incomplete' ? 3 : 0;
      assert.equal(done.status, expected, `${start.start}: ${selected.result}`);
    }
  });

  test('explore prints the flow-wide findings in text', () => {
    // E6 is flow-wide: whatever top-level findings the JSON has must be in the text.
    const json = JSON.parse(run('explore', flow, '--json').stdout);
    const text = run('explore', flow).stdout;
    for (const finding of json.findings ?? []) assert.ok(text.includes(finding.message), finding.message);
  });

  test('a server that does not answer in time fails with exit 4', () => {
    const done = runWith({ ZENWAVE_FLOW_TIMEOUT_MS: '1' }, 'explore', flow);
    assert.equal(done.status, 4);
    assert.match(done.stderr, /timed out/);
  });

  test('usage and failures use their own exit codes', () => {
    assert.equal(run().status, 2);
    assert.equal(run('explore').status, 2);
    assert.equal(run('trace', flow).status, 2);
    assert.equal(run('explore', flow, '--semantics', 'delivery').status, 2);
    assert.equal(run('explore', flow, '--semantics', ' =x').status, 2);
    assert.equal(run('explore', flow, '--semantics', 'delivery= ').status, 2);
    const missing = run('explore', join(packageDir, 'nope.zfl'));
    assert.equal(missing.status, 4);
    assert.match(missing.stderr, /cannot read/);
    const unknown = run('explore', flow, '--semantics', 'nope=x');
    assert.equal(unknown.status, 4);
    assert.match(unknown.stderr, /nope/);
  });
});
