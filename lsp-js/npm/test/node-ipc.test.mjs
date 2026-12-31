// Wire test for the Node entry point of @zenwave360/lsp-js: forks the packaged server as a child process
// and speaks LSP to it over child-process IPC, as vscode-languageclient's TransportKind.ipc does.
import assert from 'node:assert/strict';
import { fork } from 'node:child_process';
import { createServer } from 'node:http';
import { cpSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, symlinkSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { after, afterEach, before, describe, test } from 'node:test';
import { createMessageConnection, IPCMessageReader, IPCMessageWriter } from 'vscode-jsonrpc/node.js';

const packageDir = process.env.LSP_JS_PACKAGE_DIR;
assert.ok(packageDir, 'LSP_JS_PACKAGE_DIR names the assembled @zenwave360/lsp-js package');
const packageJson = JSON.parse(readFileSync(join(packageDir, 'package.json'), 'utf8'));
const serverPath = join(packageDir, packageJson.exports['./node']);

const EXPECTED_CUSTOM_REQUESTS = [
  'zenwave/hierarchy',
  'zenwave/forwardReferences',
  'zenwave/reverseReferences',
  'zenwave/organizeZflServices',
  'zenwave/eventFlowViews',
  'zenwave/preview',
  'zenwave/symbolAt',
  'zenwave/statResource',
  'zenwave/readResource',
  'zenwave/indexStatus',
  'zenwave/flowExploration',
  'zenwave/flowStateGraph',
  'zenwave/flowTrace',
  'zenwave/flowWalk',
  'zenwave/dossier',
  'zenwave/navigationMap',
  'zenwave/projectFiles',
  'zenwave/specTour',
  'zenwave/conceptAt',
  'zenwave/workspaceStatus',
];

const checkoutUri = 'file:///workspace/checkout.zfl';
const checkoutText = [
  'systems {',
  '    @zdl("orders/model.zdl")',
  '    Orders {',
  '        service OrderService {',
  '            commands: createOrder',
  '        }',
  '    }',
  '}',
  '',
  'flow CheckoutFlow {',
  '    @actor(Customer)',
  '    start CheckoutStarted {',
  '    }',
  '',
  '    when CheckoutStarted do createOrder {',
  '        service Orders.OrderService',
  '        emits OrderCreated',
  '        emits OrderRejected',
  '    }',
  '',
  '    end {',
  '        completed: OrderCreated',
  '        rejected: OrderRejected',
  '    }',
  '}',
  '',
].join('\n');
const brokenZflUri = 'file:///workspace/broken.zfl';
const brokenZflText = 'flow Broken {\n    when {{ do\n';
const recursiveOpenApiUri = 'file:///workspace/orders-openapi.yml';
const recursiveOpenApiText = readFileSync(new URL('./fixtures/orders-openapi.yml', import.meta.url), 'utf8');
const REQUEST_FAILED = -32803;
const INVALID_PARAMS = -32602;

const HIERARCHY_NODE_KEYS = ['id', 'label', 'kind', 'language', 'sourceUri', 'sourceRange', 'children', 'relatedResources', 'uiHints', 'viewNodeIds'];

function flatten(node) {
  return [node, ...node.children.flatMap(flatten)];
}

function assertHierarchyNode(node, path = node.label) {
  for (const key of HIERARCHY_NODE_KEYS) assert.ok(key in node, `${path} has ${key}: ${JSON.stringify(node)}`);
  assert.equal(typeof node.sourceRange.start.line, 'number', `${path} sourceRange`);
  assert.ok(Array.isArray(node.children) && Array.isArray(node.relatedResources), path);
  let depth = 1;
  for (const child of node.children) depth = Math.max(depth, 1 + assertHierarchyNode(child, `${path}/${child.label}`));
  return depth;
}

function requestFailure(server, method, params) {
  return server.connection.sendRequest(method, params).then(
    (result) => assert.fail(`${method} answered ${JSON.stringify(result)} instead of an error`),
    (error) => error,
  );
}

function within(seconds, promise, description) {
  let timeout;
  return Promise.race([
    promise,
    new Promise((_, reject) => {
      timeout = setTimeout(() => reject(new Error(`${description} did not answer within ${seconds}s`)), seconds * 1_000);
    }),
  ]).finally(() => clearTimeout(timeout));
}

const ordersUri = 'file:///workspace/orders.zdl';
const ordersText = [
  'entity Customer {',
  '    name String required',
  '}',
  '',
  'entity CustomerOrder {',
  '    customer Customer',
  '    total Integer',
  '}',
  '',
].join('\n');
const brokenUri = 'file:///workspace/broken.zdl';
const brokenText = [
  'entity Customer {',
  '    name String required',
  '}',
  '',
  'aggregate CustomerAggregate(MissingEntity) {',
  '}',
  '',
].join('\n');

function startServer(args) {
  const child = fork(serverPath, args, { stdio: ['ignore', 'pipe', 'pipe', 'ipc'] });
  let stderr = '';
  child.stderr.on('data', (chunk) => { stderr += chunk; });
  child.stdout.resume();
  const connection = createMessageConnection(new IPCMessageReader(child), new IPCMessageWriter(child));
  const diagnostics = new Map();
  const diagnosticWaiters = [];
  const logs = [];
  connection.onNotification('window/logMessage', (params) => logs.push(params));
  connection.onNotification('textDocument/publishDiagnostics', (params) => {
    diagnostics.set(params.uri, params.diagnostics);
    for (const waiter of diagnosticWaiters.splice(0)) waiter();
  });
  connection.onRequest(() => null);
  connection.listen();
  const exited = new Promise((resolve) => child.on('exit', (code) => resolve(code)));
  return {
    child,
    connection,
    exited,
    stderr: () => stderr,
    logs,
    async diagnosticsFor(uri) {
      while (!diagnostics.has(uri)) {
        await new Promise((resolve) => diagnosticWaiters.push(resolve));
      }
      const result = diagnostics.get(uri);
      diagnostics.delete(uri);
      return result;
    },
  };
}

function initializeParams() {
  return {
    processId: process.pid,
    rootUri: null,
    capabilities: {},
    initializationOptions: { zenwave: { projectManifestUri: 'file:///workspace/zenwave-architecture.yml' } },
  };
}

describe('Node IPC entry point', { timeout: 120_000 }, () => {
  let server;

  before(() => {
    server = startServer(['--node-ipc']);
  });

  after(() => {
    if (server.child.exitCode === null) server.child.kill();
  });

  test('initialize advertises capabilities and custom requests', async () => {
    const result = await server.connection.sendRequest('initialize', initializeParams());
    assert.equal(result.serverInfo.name, 'zenwave-lsp');
    assert.equal(result.serverInfo.version, packageJson.version);
    assert.equal(result.capabilities.textDocumentSync, 2);
    assert.equal(result.capabilities.hoverProvider, true);
    assert.equal(result.capabilities.definitionProvider, true);
    assert.equal(result.capabilities.documentSymbolProvider, true);
    assert.equal(result.capabilities.documentFormattingProvider, true);
    assert.deepEqual(result.capabilities.experimental.customRequests, EXPECTED_CUSTOM_REQUESTS);
    assert.deepEqual(result.capabilities.experimental.customNotifications, ['zenwave/pluginCatalogue']);
    assert.equal(result.capabilities.experimental.previewModes, true);
    assert.equal(result.capabilities.experimental.organizeModes, true);
    assert.equal(result.capabilities.experimental.flowVariants, true);
    assert.equal(result.capabilities.experimental.savedPositions, true);
    const languageIds = result.capabilities.experimental.moduleSelectors.map((selector) => selector.languageId);
    assert.ok(languageIds.includes('zdl') && languageIds.includes('zfl'), JSON.stringify(languageIds));
    await server.connection.sendNotification('initialized', {});
  });

  test('an opened ZDL document with a problem publishes diagnostics', async () => {
    await server.connection.sendNotification('textDocument/didOpen', {
      textDocument: { uri: brokenUri, languageId: 'zdl', version: 1, text: brokenText },
    });
    const diagnostics = await server.diagnosticsFor(brokenUri);
    assert.ok(diagnostics.length > 0, 'diagnostics for an aggregate of an unknown entity');
    assert.ok(diagnostics[0].range.start.line >= 0);
    assert.ok([1, 2, 3, 4].includes(diagnostics[0].severity));
  });

  test('a valid ZDL document is served: diagnostics, hover, symbols and zenwave/hierarchy', async () => {
    await server.connection.sendNotification('textDocument/didOpen', {
      textDocument: { uri: ordersUri, languageId: 'zdl', version: 1, text: ordersText },
    });
    assert.deepEqual(await server.diagnosticsFor(ordersUri), []);

    const hover = await server.connection.sendRequest('textDocument/hover', {
      textDocument: { uri: ordersUri },
      position: { line: 5, character: 15 },
    });
    assert.equal(hover?.contents?.kind, 'markdown');

    const symbols = await server.connection.sendRequest('textDocument/documentSymbol', { textDocument: { uri: ordersUri } });
    const names = JSON.stringify(symbols);
    assert.ok(names.includes('"CustomerOrder"'), names);

    const hierarchy = await server.connection.sendRequest('zenwave/hierarchy', { uri: ordersUri });
    assert.ok(Array.isArray(hierarchy) && hierarchy.length > 0);
    for (const key of ['id', 'label', 'kind', 'language', 'sourceUri', 'sourceRange', 'children', 'relatedResources', 'uiHints']) {
      assert.ok(key in hierarchy[0], `hierarchy node has ${key}`);
    }
  });

  test('opening OpenAPI with recursive schemas still serves this and other documents', async () => {
    await server.connection.sendNotification('textDocument/didOpen', {
      textDocument: { uri: recursiveOpenApiUri, languageId: 'yaml', version: 1, text: recursiveOpenApiText },
    });
    assert.deepEqual(await within(10, server.diagnosticsFor(recursiveOpenApiUri), 'OpenAPI diagnostics'), []);

    const openApiHover = await within(10, server.connection.sendRequest('textDocument/hover', {
      textDocument: { uri: recursiveOpenApiUri }, position: { line: 33, character: 16 },
    }), 'OpenAPI hover');
    assert.equal(openApiHover?.contents?.kind, 'markdown');

    const zdlHover = await within(10, server.connection.sendRequest('textDocument/hover', {
      textDocument: { uri: ordersUri }, position: { line: 5, character: 15 },
    }), 'already open ZDL hover');
    assert.equal(zdlHover?.contents?.kind, 'markdown');
  });

  test('incremental changes are applied', async () => {
    const line = brokenText.split('\n')[4];
    const start = line.indexOf('MissingEntity');
    await server.connection.sendNotification('textDocument/didChange', {
      textDocument: { uri: brokenUri, version: 2 },
      contentChanges: [{
        range: { start: { line: 4, character: start }, end: { line: 4, character: start + 'MissingEntity'.length } },
        text: 'Customer',
      }],
    });
    assert.deepEqual(await server.diagnosticsFor(brokenUri), []);
  });

  test('zenwave/hierarchy nodes serialise recursively, and the reference requests answer over the wire', async () => {
    await server.connection.sendNotification('textDocument/didOpen', {
      textDocument: { uri: checkoutUri, languageId: 'zfl', version: 1, text: checkoutText },
    });
    const hierarchy = await server.connection.sendRequest('zenwave/hierarchy', { uri: checkoutUri });
    assert.ok(Array.isArray(hierarchy) && hierarchy.length > 0);
    const depth = Math.max(...hierarchy.map((node) => assertHierarchyNode(node)));
    assert.ok(depth >= 4, `systems > system > service > command, got depth ${depth}`);

    const system = hierarchy.flatMap((node) => node.children).find((node) => node.kind === 'system');
    assert.ok(system, JSON.stringify(hierarchy));
    assert.equal(system.label, 'Orders');
    assert.equal(system.relatedResources[0].relationType, 'declares-domain');
    assert.ok(!('range' in system.relatedResources[0]), 'a null range is omitted');

    const forward = await server.connection.sendRequest('zenwave/forwardReferences', { uri: checkoutUri, semanticId: system.id });
    assert.ok(Array.isArray(forward) && forward.length > 0, JSON.stringify(forward));
    assert.equal(forward[0].relationType, 'declares-domain');
    assert.equal(typeof forward[0].uri, 'string');
    const reverse = await server.connection.sendRequest('zenwave/reverseReferences', { uri: checkoutUri, semanticId: system.id });
    assert.ok(Array.isArray(reverse));

    const organized = await server.connection.sendRequest('zenwave/organizeZflServices', { uri: checkoutUri });
    assert.ok(organized === null || typeof organized === 'string');
  });

  test('zenwave/workspaceStatus and zenwave/conceptAt answer when the manifest cannot be opened', async () => {
    const status = await server.connection.sendRequest('zenwave/workspaceStatus', {});
    assert.equal(status.state, 'failed', JSON.stringify(status));
    assert.equal(status.manifestUri, 'file:///workspace/zenwave-architecture.yml');
    assert.equal(typeof status.message, 'string');
    const concepts = await server.connection.sendRequest('zenwave/conceptAt', {
      uri: checkoutUri,
      position: { line: 0, character: 0 },
    });
    assert.deepEqual(concepts, { concepts: [], truncated: false, architectureResolved: false });
    await assert.rejects(server.connection.sendRequest('zenwave/conceptAt', {}), /uri is required/);
  });

  test('zenwave/eventFlowViews returns the laid-out flow and service view models', async () => {
    const views = await server.connection.sendRequest('zenwave/eventFlowViews', { textDocument: { uri: checkoutUri } });
    assert.deepEqual(Object.keys(views).sort(), ['flowGraph', 'serviceGraph', 'variantTree', 'variants']);
    assert.deepEqual(views.variants.map((variant) => variant.id), ['sequence:completed:0', 'sequence:rejected:1']);
    assert.deepEqual(views.variants.map((variant) => variant.outcome), ['completed', 'rejected']);
    assert.deepEqual(views.variantTree.map((group) => group.outcome), ['completed', 'rejected']);
    assert.deepEqual(views.variantTree[0].nodes.map((node) => node.id), ['sequence:completed:0']);
    assert.equal(views.flowGraph.schema, 'zfl.eventflow.view@1');
    assert.equal(views.serviceGraph.schema, 'zfl.services.view@1');
    assert.ok(views.flowGraph.nodes.length > 0);
    for (const node of views.flowGraph.nodes) {
      assert.equal(typeof node.position?.x, 'number', JSON.stringify(node));
      assert.equal(typeof node.dimensions?.width, 'number', JSON.stringify(node));
      assert.equal(typeof node.sourceRef?.line, 'number', JSON.stringify(node));
    }
    assert.ok(views.flowGraph.edges.length > 0);
    assert.equal(typeof views.flowGraph.layout.engine, 'string');
    assert.ok(views.serviceGraph.nodes.every((node) => typeof node.position?.y === 'number'));
    assert.ok(!JSON.stringify(views).includes('null'), 'null properties are omitted');

    const variant = await server.connection.sendRequest('zenwave/eventFlowViews', {
      textDocument: { uri: checkoutUri }, variant: 'sequence:completed:0',
    });
    assert.ok(variant.flowGraph.nodes.length < views.flowGraph.nodes.length);
    assert.deepEqual(variant.serviceGraph, views.serviceGraph);

    const positions = Object.fromEntries(views.flowGraph.nodes.map((node) => [node.id, { x: 11, y: 13 }]));
    const placed = await server.connection.sendRequest('zenwave/eventFlowViews', { textDocument: { uri: checkoutUri }, positions });
    assert.deepEqual(placed.savedPositions, { applied: true });
    assert.ok(placed.flowGraph.nodes.every((node) => node.position.x === 11 && node.position.y === 13));
    await assert.rejects(
      server.connection.sendRequest('zenwave/eventFlowViews', { textDocument: { uri: checkoutUri }, positions: 'x' }),
      /positions must be an object/,
    );
  });

  test('zenwave/preview offers the variant tree only to a request that asks for it', async () => {
    const asked = await server.connection.sendRequest('zenwave/preview', { textDocument: { uri: checkoutUri }, sequenceRenderMode: 'SEPARATE_VARIANTS', sequenceTree: true });
    assert.deepEqual(asked.sequenceTree.map((group) => group.outcome), ['completed', 'rejected']);
    assert.deepEqual(asked.sequenceTree.flatMap((group) => group.nodes.map((node) => node.id)), ['sequence:completed:0', 'sequence:rejected:1']);
    await assert.rejects(
      server.connection.sendRequest('zenwave/preview', { textDocument: { uri: checkoutUri }, sequenceTree: 'yes' }),
      /sequenceTree must be a boolean/,
    );
    const one = await server.connection.sendRequest('zenwave/preview', { textDocument: { uri: checkoutUri }, sequenceRenderMode: 'SEPARATE_VARIANTS', representationId: 'sequence:rejected:1' });
    assert.deepEqual(one.representations.map((r) => r.id), ['sequence:rejected:1']);
    await assert.rejects(
      server.connection.sendRequest('zenwave/preview', { textDocument: { uri: checkoutUri }, representationId: 3 }),
      /representationId must be a string/,
    );
    await assert.rejects(
      server.connection.sendRequest('zenwave/preview', { textDocument: { uri: checkoutUri }, representationId: 'nope' }),
      /unknown representation: nope/,
    );
  });

  test('zenwave/preview returns ordered representations for ZFL and ZDL', async () => {
    const zfl = await server.connection.sendRequest('zenwave/preview', { textDocument: { uri: checkoutUri } });
    assert.deepEqual(zfl.representations.map((r) => r.id), ['flowchart', 'sequence:completed:0', 'sequence:rejected:1']);
    assert.equal(zfl.defaultRepresentationId, 'sequence:completed:0');
    for (const representation of zfl.representations) {
      const sequence = representation.id !== 'flowchart';
      assert.deepEqual(Object.keys(representation).sort(), sequence ? ['content', 'format', 'id', 'outcome', 'title'] : ['content', 'format', 'id', 'title']);
      assert.equal(representation.format, 'MERMAID');
    }
    assert.equal('sequenceTree' in zfl, false, 'the tree is only built when asked for');
    assert.equal(zfl.representations[0].title, 'Flowchart');
    assert.ok(zfl.representations[0].content.startsWith('flowchart'));

    const separate = await server.connection.sendRequest('zenwave/preview', {
      textDocument: { uri: checkoutUri },
      sequenceRenderMode: 'SEPARATE_VARIANTS',
    });
    assert.equal(separate.representations[0].id, 'flowchart');

    const zdl = await server.connection.sendRequest('zenwave/preview', { textDocument: { uri: ordersUri } });
    assert.deepEqual(zdl.representations.map(({ id, title, format }) => ({ id, title, format })), [
      { id: 'domain', title: 'Domain model', format: 'MARKDOWN' },
    ]);
    assert.equal(zdl.defaultRepresentationId, 'domain');
    assert.ok(zdl.representations[0].content.includes('Customer'));

    const diagrams = await server.connection.sendRequest('zenwave/preview', { textDocument: { uri: ordersUri }, mode: 'diagrams' });
    assert.deepEqual(diagrams.representations.map(({ id, group, format }) => ({ id, group, format })), [
      { id: 'other-entities', group: 'Unused entities and enums', format: 'MERMAID' },
    ]);

    await server.connection.sendNotification('textDocument/didOpen', {
      textDocument: { uri: 'file:///workspace/orders.zw', languageId: 'zw', version: 1, text: ordersText },
    });
    const zw = await server.connection.sendRequest('zenwave/preview', { textDocument: { uri: 'file:///workspace/orders.zw' } });
    assert.deepEqual(zw.representations.map(({ id, format }) => ({ id, format })), [{ id: 'configuration', format: 'MARKDOWN' }]);
    assert.equal(zw.defaultRepresentationId, 'configuration');
    await server.connection.sendNotification('textDocument/didOpen', {
      textDocument: { uri: 'file:///workspace/broken.zw', languageId: 'zw', version: 1, text: 'entity Customer {\n  name String required\n  ) ) )\n}\n' },
    });
    const brokenZw = await requestFailure(server, 'zenwave/preview', { textDocument: { uri: 'file:///workspace/broken.zw' } });
    assert.equal(brokenZw.code, REQUEST_FAILED);
    assert.equal(brokenZw.data.kind, 'documentUnreadable');
  });

  test('zenwave/preview never serves model-controlled annotation text as an image or script', async () => {
    const zdlWith = (api) => [
      'entity Order { name String }',
      'aggregate OrderAggregate(Order) {}',
      'service Orders for (OrderAggregate) {',
      `    @asyncapi(api: "${api}", channel: "c")`,
      '    create(Order) Order',
      '}',
      '',
    ].join('\n');
    const previewOf = async (uri, api) => {
      await server.connection.sendNotification('textDocument/didOpen', {
        textDocument: { uri, languageId: 'zdl', version: 1, text: zdlWith(api) },
      });
      const preview = await server.connection.sendRequest('zenwave/preview', { textDocument: { uri } });
      const [representation] = preview.representations;
      assert.equal(representation.format, 'MARKDOWN');
      return representation.content;
    };
    const image = await previewOf('file:///workspace/hostile-image.zdl', '![x](https://example.invalid/preview-probe.png)');
    assert.ok(!image.includes('![x](https://example.invalid'), image);
    const script = await previewOf('file:///workspace/hostile-script.zdl', '<script>alert(1)</script>');
    assert.ok(!script.includes('<script'), script);
  });

  test('documents that cannot answer are errors with a kind, never empty results', async () => {
    await server.connection.sendNotification('textDocument/didOpen', {
      textDocument: { uri: brokenZflUri, languageId: 'zfl', version: 1, text: brokenZflText },
    });
    for (const method of ['zenwave/preview', 'zenwave/eventFlowViews']) {
      const unreadable = await requestFailure(server, method, { textDocument: { uri: brokenZflUri } });
      assert.equal(unreadable.code, REQUEST_FAILED);
      assert.equal(unreadable.data.kind, 'documentUnreadable');
      assert.ok(unreadable.data.diagnostics.length > 0);
      assert.equal(typeof unreadable.data.diagnostics[0].range.start.line, 'number');
      assert.equal(unreadable.data.diagnostics[0].severity, 1);

      const notFound = await requestFailure(server, method, { textDocument: { uri: 'file:///workspace/never-opened.zfl' } });
      assert.equal(notFound.code, REQUEST_FAILED);
      assert.deepEqual(notFound.data, { kind: 'documentNotFound' });
    }
    const unsupported = await requestFailure(server, 'zenwave/eventFlowViews', { textDocument: { uri: ordersUri } });
    assert.equal(unsupported.code, REQUEST_FAILED);
    assert.deepEqual(unsupported.data, { kind: 'unsupportedDocument' });

    const badMode = await requestFailure(server, 'zenwave/preview', { textDocument: { uri: checkoutUri }, sequenceRenderMode: 'SIDEWAYS' });
    assert.equal(badMode.code, INVALID_PARAMS);
    const noDocument = await requestFailure(server, 'zenwave/preview', {});
    assert.equal(noDocument.code, INVALID_PARAMS);
  });

  test('zenwave/hierarchy reads documents that are not open, and nodes point at the declaring ZDL', async () => {
    const workspace = mkdtempSync(join(tmpdir(), 'zenwave-ipc-'));
    mkdirSync(join(workspace, 'orders'));
    const zdlPath = join(workspace, 'orders', 'model.zdl');
    writeFileSync(zdlPath, ['entity Order {', '    total Integer', '}', '', 'service OrderService for (Order) {', '    createOrder(Order) Order', '}', ''].join('\n'));
    const zflPath = join(workspace, 'checkout.zfl');
    writeFileSync(zflPath, checkoutText);
    const zdlUri = pathToFileURL(zdlPath).href;
    const zflUri = pathToFileURL(zflPath).href;

    const hierarchy = await server.connection.sendRequest('zenwave/hierarchy', { uri: zflUri });
    hierarchy.forEach((node) => assertHierarchyNode(node));
    const nodes = hierarchy.flatMap(flatten);
    assert.equal(nodes.find((node) => node.kind === 'system').sourceUri, zdlUri);
    const command = nodes.find((node) => node.kind === 'command');
    assert.equal(command.sourceUri, zdlUri, JSON.stringify(command));
    assert.deepEqual(command.viewNodeIds, ['command:createOrder']);
    assert.ok(command.relatedResources.some((target) => target.relationType === 'referenced-by' && target.uri === zflUri));

    const missing = await requestFailure(server, 'zenwave/hierarchy', { uri: pathToFileURL(join(workspace, 'missing.zdl')).href });
    assert.equal(missing.code, REQUEST_FAILED);
    assert.deepEqual(missing.data, { kind: 'documentNotFound' });
    assert.deepEqual(await server.connection.sendRequest('zenwave/hierarchy', { uri: pathToFileURL(join(workspace, 'notes.txt')).href }), []);
    assert.equal((await requestFailure(server, 'zenwave/hierarchy', {})).code, INVALID_PARAMS);
  });

  test('zenwave/symbolAt resolves a position into what the reference requests take', async () => {
    const lines = checkoutText.split('\n');
    const at = (line, character, uri = checkoutUri) => ({ textDocument: { uri }, position: { line, character } });
    const system = await server.connection.sendRequest('zenwave/symbolAt', at(lines.indexOf('    Orders {'), 6));
    assert.deepEqual(Object.keys(system).sort(), ['range', 'semanticId', 'uri']);
    assert.equal(system.semanticId, `${checkoutUri}#systems.Orders`);
    const forward = await server.connection.sendRequest('zenwave/forwardReferences', { uri: system.uri, semanticId: system.semanticId });
    assert.equal(forward[0].relationType, 'declares-domain');

    const whenLine = lines.findIndex((line) => line.includes('do createOrder'));
    const command = await server.connection.sendRequest('zenwave/symbolAt', at(whenLine, lines[whenLine].indexOf('createOrder') + 2));
    assert.equal(command.semanticId, `${checkoutUri}#flows.CheckoutFlow.commands.createOrder`);
    const uses = await server.connection.sendRequest('zenwave/forwardReferences', { uri: checkoutUri, semanticId: command.semanticId });
    assert.equal(uses[0].relationType, 'uses');

    assert.equal(await server.connection.sendRequest('zenwave/symbolAt', at(lines.indexOf(''), 0)), null);
    const notOpen = await requestFailure(server, 'zenwave/symbolAt', at(0, 0, 'file:///workspace/never-opened.zfl'));
    assert.deepEqual(notOpen.data, { kind: 'documentNotFound' });
    assert.equal((await requestFailure(server, 'zenwave/symbolAt', { textDocument: { uri: checkoutUri } })).code, INVALID_PARAMS);
  });

  test('a listed @zdl resolves to the first location that exists, and warns listing all when none does', async () => {
    const zflUri = 'file:///workspace/list/checkout.zfl';
    const zdlUri = 'file:///workspace/list/orders/model.zdl';
    const zfl = checkoutText.replace('@zdl("orders/model.zdl")', '@zdl("orders/nowhere.zdl", "orders/model.zdl")');
    const zdl = 'entity Order {\n    total Integer\n}\n\nservice OrderService for (Order) {\n    createOrder(Order) Order\n}\n';
    await server.connection.sendNotification('textDocument/didOpen', {
      textDocument: { uri: zflUri, languageId: 'zfl', version: 1, text: zfl },
    });
    await server.connection.sendNotification('textDocument/didOpen', {
      textDocument: { uri: zdlUri, languageId: 'zdl', version: 1, text: zdl },
    });
    const line = zfl.split('\n').findIndex((l) => l.includes('do createOrder'));
    const result = await within(10, server.connection.sendRequest('textDocument/definition', {
      textDocument: { uri: zflUri }, position: { line, character: zfl.split('\n')[line].indexOf('createOrder') + 2 },
    }), 'definition');
    assert.equal(result.length, 1, JSON.stringify(result));
    assert.equal(result[0].uri, zdlUri);
    assert.equal(result[0].range.start.line, 5);

    const missingUri = 'file:///workspace/list-missing/checkout.zfl';
    await server.connection.sendNotification('textDocument/didOpen', {
      textDocument: { uri: missingUri, languageId: 'zfl', version: 1, text: checkoutText.replace('@zdl("orders/model.zdl")', '@zdl("orders/a.zdl", "orders/b.zdl")') },
    });
    let link;
    for (let attempt = 0; attempt < 5 && !link; attempt++) {
      const diagnostics = await within(10, server.diagnosticsFor(missingUri), 'link diagnostics');
      link = diagnostics.find((d) => d.code === 'zfl.zdl-not-found');
    }
    assert.ok(link, 'a link diagnostic');
    assert.equal(link.message, 'ZDL of system Orders not found: orders/a.zdl, orders/b.zdl');
    assert.equal(link.range.start.line, 1);
  });

  test('an open flow is explored against its ZDL: warnings with the trace, and zenwave/flowExploration', async () => {
    const zdlUri = 'file:///workspace/shop/shop.zdl';
    const zflUri = 'file:///workspace/shop/order.zfl';
    const zdl = [
      '@aggregate', '@lifecycle(field: status, initial: CREATED)', 'entity Order {', '    orderId String required unique', '    status OrderStatus', '}',
      'enum OrderStatus { CREATED, CONFIRMED, CANCELLED }',
      '@aggregate', '@lifecycle(field: status, initial: AUTHORIZED)', 'entity Payment {', '    orderId String required unique', '    status PaymentStatus', '}',
      'enum PaymentStatus { AUTHORIZED, DECLINED, CAPTURED }',
      'input OrderInput { orderId String }',
      'service OrderService for (Order) {', '    @transition(to: CREATED)', '    placeOrder(OrderInput) Order',
      '    @transition(from: CREATED, to: CONFIRMED)', '    confirmOrder(OrderInput) Order',
      '    @transition(from: [CREATED, CONFIRMED], to: CANCELLED)', '    cancelOrder(OrderInput) Order', '}',
      'service PaymentService for (Payment) {', '    @transition(to: [AUTHORIZED, DECLINED])', '    authorizePayment(OrderInput) Payment',
      '    @transition(from: AUTHORIZED, to: CAPTURED)', '    capturePayment(OrderInput) Payment', '}',
    ].join('\n');
    const zfl = [
      'systems {', '    @zdl("shop.zdl")', '    Shop {',
      '        service OrderService { commands: placeOrder, confirmOrder, cancelOrder }',
      '        service PaymentService { commands: authorizePayment, capturePayment }', '    }', '}', '',
      'flow OrderFlow {', '    view OrderView by Order.orderId {', '        Order', '        Payment.orderId', '    }',
      '    start PlaceOrder {', '        orderId String', '    }',
      '    when PlaceOrder do placeOrder {', '        service Shop.OrderService', '        emits OrderPlaced', '    }',
      '    when OrderPlaced do authorizePayment {', '        service Shop.PaymentService', '        @outcome(authorized)', '        emits PaymentAuthorized',
      '        @outcome(declined)', '        emits PaymentDeclined', '    }',
      '    when PaymentAuthorized do confirmOrder {', '        service Shop.OrderService', '        emits OrderConfirmed', '    }',
      '    when OrderConfirmed do capturePayment {', '        service Shop.PaymentService', '        emits PaymentCaptured', '    }',
      '    when PaymentDeclined do cancelOrder {', '        service Shop.OrderService', '        emits OrderCancelled', '    }',
      '    end {', '        completed: PaymentCaptured { Order: CONFIRMED, Payment: CAPTURED }', '    }', '}',
    ].join('\n');
    await server.connection.sendNotification('textDocument/didOpen', { textDocument: { uri: zdlUri, languageId: 'zdl', version: 1, text: zdl } });
    await server.connection.sendNotification('textDocument/didOpen', { textDocument: { uri: zflUri, languageId: 'zfl', version: 1, text: zfl } });

    let stuck;
    for (let attempt = 0; attempt < 10 && !stuck; attempt++) {
      const diagnostics = await within(10, server.diagnosticsFor(zflUri), 'flow diagnostics');
      stuck = diagnostics.find((d) => d.code === 'zfl.explore.E1');
    }
    assert.ok(stuck, 'an explorer diagnostic');
    assert.equal(stuck.severity, 2);
    assert.ok(stuck.message.startsWith('the flow stops with no end reached'), stuck.message);
    assert.ok(stuck.relatedInformation[0].message.startsWith('how: ') && stuck.relatedInformation[1].message.startsWith('expected: '));
    assert.equal(stuck.range.start.line, zfl.split('\n').findIndex((l) => l.includes('when PaymentDeclined do cancelOrder')));
    assert.deepEqual(
      stuck.relatedInformation.slice(3).map((entry) => entry.message.split(': ')[1].split(' ')[0]),
      ['placeOrder', 'authorizePayment', 'cancelOrder'],
    );
    assert.equal(stuck.relatedInformation.at(-1).location.uri, zflUri);

    const result = await server.connection.sendRequest('zenwave/flowExploration', {
      textDocument: { uri: zflUri }, semantics: { delivery: 'atLeastOnce' }, checks: ['E1'],
    });
    assert.equal(result.flow, 'OrderFlow');
    assert.equal(result.result, 'violations');
    assert.equal(result.semantics.delivery, 'atLeastOnce');
    assert.deepEqual(result.starts[0].findings.map((f) => f.check), ['E1']);
    for (const params of [
      { textDocument: { uri: zflUri }, semantics: { nope: 'x' } },
      { textDocument: { uri: zflUri }, semantics: { delivery: 'sometimes' } },
      { textDocument: { uri: zflUri }, checks: ['E9'] },
      { textDocument: { uri: zflUri }, flow: 'Other' },
      { textDocument: { uri: zflUri }, semantics: [] },
      {},
    ]) {
      assert.equal((await requestFailure(server, 'zenwave/flowExploration', params)).code, INVALID_PARAMS, JSON.stringify(params));
    }
    const notOpen = await requestFailure(server, 'zenwave/flowExploration', { textDocument: { uri: 'file:///workspace/never-opened.zfl' } });
    assert.deepEqual(notOpen.data, { kind: 'documentNotFound' });

    const graph = await server.connection.sendRequest('zenwave/flowStateGraph', { textDocument: { uri: zflUri }, start: 'PlaceOrder' });
    assert.equal(graph.start, 'PlaceOrder');
    assert.ok(graph.nodes.length > 1 && graph.edges.length > 0);
    const finding = result.starts[0].findings[0];
    const trace = await server.connection.sendRequest('zenwave/flowTrace', {
      textDocument: { uri: zflUri }, finding: { check: finding.check, line: finding.range.line },
      semantics: { delivery: 'atLeastOnce' }, checks: ['E1'],
    });
    assert.ok(trace.mermaid.startsWith('sequenceDiagram'));
    assert.equal(trace.trace.length, finding.trace.length);
    assert.equal((await requestFailure(server, 'zenwave/flowTrace', { textDocument: { uri: zflUri } })).code, INVALID_PARAMS);
    assert.equal((await requestFailure(server, 'zenwave/flowStateGraph', { textDocument: { uri: zflUri }, start: 'Nope' })).code, INVALID_PARAMS);

    const walk = await server.connection.sendRequest('zenwave/flowWalk', { textDocument: { uri: zflUri } });
    assert.equal(walk.flow, 'OrderFlow');
    assert.ok(walk.variants.length > 0 && walk.variants.every((v) => typeof v.variantId === 'string' && typeof v.failing === 'boolean'));
    assert.equal((await requestFailure(server, 'zenwave/flowWalk', { textDocument: { uri: zflUri }, flow: 'Other' })).code, INVALID_PARAMS);
  });

  test('FX/20: the new switches, the graph members and stories, and the may fail inlay hint', async () => {
    const dir = 'file:///workspace/fx20';
    const stock = [
      '@aggregate', '@lifecycle(field: status, initial: RESERVED)',
      'entity Reservation { orderId String required unique  status ReservationStatus }', 'enum ReservationStatus { RESERVED, RELEASED }',
      'input StockInput { orderId String }', 'service StockService for (Reservation) {',
      '    @transition(to: RESERVED)', '    reserve(StockInput) Reservation',
      '    @transition(from: RESERVED, to: RELEASED)', '    release(StockInput) Reservation',
      '    @transition(from: RESERVED, to: RELEASED)', '    expire(StockInput) Reservation', '}',
    ].join('\n');
    const pay = [
      '@aggregate', '@lifecycle(field: status, initial: STARTED)',
      'entity Payment { orderId String required unique  status PaymentStatus }', 'enum PaymentStatus { STARTED, DONE }',
      'input PayInput { orderId String }', 'service PayService for (Payment) {',
      '    @transition(to: STARTED)', '    pay(PayInput) Payment',
      '    getPayment(PayInput) Payment? | PaymentLookupFailed | PaymentGone', '}',
    ].join('\n');
    const zfl = [
      'systems {', '    @zdl("stock.zdl")', '    Stock { service StockService { commands: reserve, release, expire } }',
      '    @zdl("pay.zdl")', '    Pay { service PayService { commands: pay, getPayment } }', '}',
      'flow F {', '    view V by Reservation.orderId { Reservation Payment.orderId }', '    start Go { orderId String }',
      '    when Go do reserve {', '        service Stock.StockService', '        emits Reserved', '    }',
      '    when Reserved do pay {', '        service Pay.PayService', '        emits Paid', '    }',
      '    timer after Reserved "10 minutes" do expire {', '        service Stock.StockService',
      '        call getPayment returns Payment', '        on { Payment: not none } noop("payment owns the end")', '        emits Expired', '    }',
      '    do getPayment {', '        service Pay.PayService', '    }',
      '    end {', '        paid: Paid { Reservation: RESERVED }', '        expired: Expired { Reservation: RELEASED }', '    }', '}',
    ].join('\n');
    const zflUri = `${dir}/order.zfl`;
    for (const [name, languageId, text] of [['stock.zdl', 'zdl', stock], ['pay.zdl', 'zdl', pay], ['order.zfl', 'zfl', zfl]]) {
      await server.connection.sendNotification('textDocument/didOpen', { textDocument: { uri: `${dir}/${name}`, languageId, version: 1, text } });
    }

    const result = await server.connection.sendRequest('zenwave/flowExploration', {
      textDocument: { uri: zflUri },
      semantics: { unlessRace: true, ruleChoice: 'perStep', crossContextRead: 'stale', joinOrdered: true, afterAsyncCall: 'sameStep' },
    });
    assert.deepEqual(
      ['unlessRace', 'ruleChoice', 'crossContextRead', 'joinOrdered', 'afterAsyncCall'].map((name) => result.semantics[name]),
      ['true', 'perStep', 'stale', 'true', 'sameStep'],
    );
    const story = result.starts.flatMap((start) => start.findings ?? []).find((finding) => finding.story).story;
    assert.deepEqual(Object.keys(story).sort(), ['expected', 'how', 'what']);

    const graph = await server.connection.sendRequest('zenwave/flowStateGraph', { textDocument: { uri: zflUri } });
    assert.deepEqual(graph.members.map((member) => member.name), ['Reservation', 'Payment']);
    assert.ok(graph.members.every((member) => typeof member.many === 'boolean' && Array.isArray(member.states)));
    assert.ok(graph.edges.every((edge) => edge.diff && Array.isArray(edge.flowNodes) && Array.isArray(edge.flowEdges)));
    assert.equal(graph.edges.find((edge) => edge.noop).noop.reason, 'payment owns the end');

    const invalid = [
      [{ unlessRace: 'maybe' }, 'semantics: unlessRace=maybe'],
      [{ ruleChoice: 'never' }, 'semantics: ruleChoice=never is not one of perTrace, perStep'],
      [{ crossContextRead: 'fresh' }, 'semantics: crossContextRead=fresh is not one of atomic, stale'],
      [{ asyncCall: 'ownStep' }, "semantics: Unknown or fixed switch 'asyncCall'"],
    ];
    for (const [semantics, message] of invalid) {
      const failure = await requestFailure(server, 'zenwave/flowExploration', { textDocument: { uri: zflUri }, semantics });
      assert.equal(failure.code, INVALID_PARAMS);
      assert.equal(failure.message, message);
    }

    const hints = await server.connection.sendRequest('textDocument/inlayHint', {
      textDocument: { uri: zflUri }, range: { start: { line: 0, character: 0 }, end: { line: 99, character: 0 } },
    });
    assert.equal(hints.length, 1);
    assert.equal(hints[0].label.trim(), 'may fail: PaymentLookupFailed, PaymentGone');
    assert.equal(hints[0].position.line, zfl.split('\n').findIndex((line) => line.includes('call getPayment returns Payment')));
  });

  test('FX/20: a qualified call, the unhandled failures as an information, the defaults and the variant ids', async () => {
    const dir = 'file:///workspace/fx20q';
    const stock = [
      '@aggregate', '@lifecycle(field: status, initial: RESERVED)',
      'entity Reservation { orderId String required unique  status ReservationStatus }', 'enum ReservationStatus { RESERVED, RELEASED }',
      'input StockInput { orderId String }', 'service StockService for (Reservation) {',
      '    @transition(to: RESERVED)', '    reserve(StockInput) Reservation',
      '    @transition(from: RESERVED, to: RELEASED)', '    release(StockInput) Reservation',
      '    @transition(from: RESERVED, to: RELEASED)', '    expire(StockInput) Reservation', '}',
    ].join('\n');
    const pay = [
      '@aggregate', '@lifecycle(field: status, initial: STARTED)',
      'entity Payment { orderId String required unique  status PaymentStatus }', 'enum PaymentStatus { STARTED, DONE }',
      'input PayInput { orderId String }', 'service PayService for (Payment) {',
      '    @transition(to: STARTED)', '    pay(PayInput) Payment',
      '    getPayment(PayInput) Payment? | PaymentLookupFailed | PaymentGone', '}',
    ].join('\n');
    const zfl = [
      'systems {', '    @zdl("stock.zdl")', '    Stock { service StockService { commands: reserve, release, expire } }',
      '    @zdl("pay.zdl")', '    Pay { service PayService { commands: pay, getPayment } }', '}',
      'flow F {', '    view V by Reservation.orderId { Reservation Payment.orderId }', '    start Go { orderId String }',
      '    when Go do reserve {', '        service Stock.StockService', '        emits Reserved', '    }',
      '    when Reserved do pay {', '        service Pay.PayService', '        emits Paid', '    }',
      '    timer after Reserved "10 minutes" do expire {', '        service Stock.StockService',
      '        call Pay.PayService.getPayment returns Payment', '        on { Payment: not none } noop("payment owns the end")', '        emits Expired', '    }',
      '    end {', '        paid: Paid { Reservation: RESERVED }', '        expired: Expired { Reservation: RELEASED }', '    }', '}',
    ].join('\n');
    const zflUri = `${dir}/order.zfl`;
    for (const [name, languageId, text] of [['stock.zdl', 'zdl', stock], ['pay.zdl', 'zdl', pay], ['order.zfl', 'zfl', zfl]]) {
      await server.connection.sendNotification('textDocument/didOpen', { textDocument: { uri: `${dir}/${name}`, languageId, version: 1, text } });
    }

    let info;
    for (let attempt = 0; attempt < 10 && !info; attempt++) {
      const diagnostics = await within(10, server.diagnosticsFor(zflUri), 'flow diagnostics');
      assert.ok(diagnostics.every((d) => d.severity !== 1 && !d.message.includes('which the flow declares')), JSON.stringify(diagnostics));
      info = diagnostics.find((d) => d.message.includes('which may fail'));
    }
    assert.ok(info, 'the information');
    assert.equal(info.severity, 3);
    assert.equal(info.message, "'expire' calls 'Pay.PayService.getPayment', which may fail: PaymentLookupFailed, PaymentGone, and no 'on' of the call handles it.");
    const result = await server.connection.sendRequest('zenwave/flowExploration', { textDocument: { uri: zflUri } });
    assert.equal(result.semantics.unlessRace, undefined);
    const views = await server.connection.sendRequest('zenwave/eventFlowViews', { textDocument: { uri: zflUri } });
    const walk = await server.connection.sendRequest('zenwave/flowWalk', { textDocument: { uri: zflUri } });
    const viewIds = views.variants.map((variant) => variant.id);
    assert.equal(new Set(viewIds).size, viewIds.length);
    assert.ok(walk.variants.every((variant) => viewIds.includes(variant.variantId)), JSON.stringify({ viewIds, walk: walk.variants.map((v) => v.variantId) }));
    const hints = await server.connection.sendRequest('textDocument/inlayHint', {
      textDocument: { uri: zflUri }, range: { start: { line: 0, character: 0 }, end: { line: 99, character: 0 } },
    });
    assert.equal(hints[0].label.trim(), 'may fail: PaymentLookupFailed, PaymentGone');
  });

  test('an unregistered request is answered with MethodNotFound', async () => {
    await assert.rejects(
      server.connection.sendRequest('zenwave/doesNotExist', { uri: ordersUri }),
      (error) => error.code === -32601,
    );
  });

  test('shutdown and exit end the process cleanly', async () => {
    await server.connection.sendRequest('shutdown');
    await server.connection.sendNotification('exit');
    assert.equal(await server.exited, 0, server.stderr());
  });
});

describe('A manifest served over http (AR-R11)', { timeout: 120_000 }, () => {
  let http;
  let server;
  const requests = [];

  before(async () => {
    http = createServer((request, response) => {
      requests.push(request.url);
      response.writeHead(200, { 'content-type': 'text/yaml' });
      response.end('domains:\n  sales:\n    services:\n      orders:\n        id: orders\n');
    });
    await new Promise((resolve) => http.listen(0, '127.0.0.1', resolve));
    server = startServer(['--node-ipc']);
  });

  after(() => {
    if (server.child.exitCode === null) server.child.kill();
    http.close();
  });

  test('the server reads the manifest from the address, once, and keeps serving', async () => {
    const manifestUri = `http://127.0.0.1:${http.address().port}/architecture/.zenwave-manifest.yml`;
    const result = await server.connection.sendRequest('initialize', {
      processId: process.pid,
      rootUri: null,
      capabilities: {},
      initializationOptions: { zenwave: { projectManifestUri: manifestUri } },
    });
    assert.equal(result.serverInfo.name, 'zenwave-lsp');
    await server.connection.sendNotification('initialized', {});
    const deadline = Date.now() + 20_000;
    while (requests.length === 0 && Date.now() < deadline) await new Promise((resolve) => setTimeout(resolve, 50));
    assert.deepEqual(requests, ['/architecture/.zenwave-manifest.yml']);

    await server.connection.sendNotification('textDocument/didOpen', {
      textDocument: { uri: ordersUri, languageId: 'zdl', version: 1, text: ordersText },
    });
    assert.deepEqual(await server.diagnosticsFor(ordersUri), []);
    assert.deepEqual(requests, ['/architecture/.zenwave-manifest.yml']);
    assert.equal(server.logs.filter((log) => /manifest/i.test(log.message)).length, 0, JSON.stringify(server.logs));
    assert.equal(server.child.exitCode, null, server.stderr());
  });
});

describe('zenwave/statResource and zenwave/readResource (AR-R4, AR-R5, AR-R6, AR-R10)', { timeout: 120_000 }, () => {
  let http;
  let server;
  let origin;
  let manifestUri;
  const requests = [];
  const manifest = (base) => [
    'config:',
    '  contentResolution: [git]',
    '  sources:',
    '    git:',
    '      provider: generic',
    `      server: ${base}`,
    '      contentUrlExpression: "${server}/${owner.id}/raw/${content.path}?token=abc123"',
    'domains:',
    '  sales:',
    '    services:',
    '      orders:',
    '        id: orders',
    '        version: 1.0.0',
    '        docs: { changelog: CHANGELOG.md }',
    '        artifacts:',
    '          - { type: openapi, path: openapi.yml, version: 0.1.0 }',
    '          - { type: openapi, path: missing.yml, version: 0.1.0 }',
    '',
  ].join('\n');

  before(async () => {
    http = createServer((request, response) => {
      requests.push(request.url);
      const path = request.url.split('?')[0];
      const bodies = {
        '/arch/.zenwave-manifest.yml': manifest(origin),
        '/orders/raw/openapi.yml': "components:\n  schemas:\n    A:\n      $ref: 'schemas/common.yml#/A'\n",
        '/orders/raw/schemas/common.yml': 'A: {}\n',
        '/orders/raw/CHANGELOG.md': '# é\n',
      };
      if (path in bodies) {
        response.writeHead(200, { 'content-type': 'text/plain' });
        response.end(bodies[path]);
      } else {
        response.writeHead(404);
        response.end('nope');
      }
    });
    await new Promise((resolve) => http.listen(0, '127.0.0.1', resolve));
    origin = `http://127.0.0.1:${http.address().port}`;
    manifestUri = `${origin}/arch/.zenwave-manifest.yml`;
    server = startServer(['--node-ipc']);
    await server.connection.sendRequest('initialize', {
      processId: process.pid,
      rootUri: null,
      capabilities: {},
      initializationOptions: { zenwave: { projectManifestUri: manifestUri } },
    });
    await server.connection.sendNotification('initialized', {});
  });

  after(() => {
    if (server.child.exitCode === null) server.child.kill();
    http.close();
  });

  const contentRequests = () => requests.filter((url) => !url.startsWith('/arch/'));
  const stat = (uri) => server.connection.sendRequest('zenwave/statResource', { uri });
  const read = (uri) => server.connection.sendRequest('zenwave/readResource', { uri });

  test('the tree data makes no content request, then stat and read make one', async () => {
    await server.connection.sendRequest('zenwave/hierarchy', { uri: manifestUri });
    assert.deepEqual(contentRequests(), []);

    const address = 'zenwave:/orders/0.1.0/openapi.yml';
    const info = await stat(address);
    assert.deepEqual(info.source, { kind: 'git' });
    assert.equal(info.type, 'file');
    assert.equal(info.readonly, true);
    assert.equal(info.uri, address);
    const content = await read(address);
    assert.equal(content.encoding, 'utf8');
    assert.equal(info.size, Buffer.byteLength(content.content));
    assert.deepEqual(contentRequests(), ['/orders/raw/openapi.yml?token=abc123']);
    await read(address);
    assert.equal(contentRequests().length, 1);
  });

  test('a document is served with its size in bytes', async () => {
    assert.equal((await stat('zenwave:/orders/1.0.0/CHANGELOG.md')).size, 5);
  });

  test('a reference found in content already read is served, and the same path from nowhere is not', async () => {
    const reference = 'zenwave:/orders/0.1.0/schemas/common.yml';
    assert.equal((await read(reference)).content, 'A: {}\n');
    await assert.rejects(read('zenwave:/orders/0.1.0/other.yml'), (error) => error.data.kind === 'resourceNotDeclared');
  });

  test('a failure lists the candidates tried, hides the token, and is not cached', async () => {
    const address = 'zenwave:/orders/0.1.0/missing.yml';
    const before = contentRequests().length;
    for (let attempt = 1; attempt <= 2; attempt++) {
      await assert.rejects(read(address), (error) => {
        assert.equal(error.code, REQUEST_FAILED);
        assert.equal(error.data.kind, 'resourceUnresolved');
        assert.deepEqual(error.data.candidates.map((candidate) => candidate.source), ['git']);
        assert.equal(error.data.candidates[0].url, `${origin}/orders/raw/missing.yml?token=<redacted>`);
        assert.ok(!JSON.stringify(error).includes('abc123'), JSON.stringify(error));
        return true;
      });
    }
    assert.equal(contentRequests().length - before, 2);
  });

  test('an address the manifest does not declare is refused with no request', async () => {
    const before = requests.length;
    for (const address of [
      'zenwave:/orders/9.9.9/openapi.yml',
      'zenwave:/orders/0.1.0/internal/secrets.yml',
      'zenwave:/orders/0.1.0/../x.yml',
      'zenwave:/nobody/0.1.0/openapi.yml',
      'file:///etc/passwd',
    ]) {
      await assert.rejects(stat(address), (error) => error.code === REQUEST_FAILED && error.data.kind === 'resourceNotDeclared', address);
      await assert.rejects(read(address), (error) => error.data.kind === 'resourceNotDeclared', address);
    }
    assert.equal(requests.length, before);
  });

  test('the remote manifest is served under its own address', async () => {
    const served = await read('zenwave:/.zenwave-manifest.yml');
    assert.equal(served.content, manifest(origin));
    assert.deepEqual((await stat('zenwave:/.zenwave-manifest.yml')).source, { kind: 'manifest' });
  });

  test('malformed params are InvalidParams', async () => {
    await assert.rejects(server.connection.sendRequest('zenwave/statResource', {}), (error) => error.code === INVALID_PARAMS);
    await assert.rejects(server.connection.sendRequest('zenwave/readResource', { uri: 3 }), (error) => error.code === INVALID_PARAMS);
  });
});

describe('zenwave/credential (AR-R7, decision 0008)', { timeout: 120_000 }, () => {
  const TOKEN = 'tok-7f3a91c2';
  let http;
  let elsewhere;
  let origin;
  let elsewhereOrigin;
  let manifestUri;
  let server;
  let plainServer;
  const contentRequests = [];
  const elsewhereHeaders = [];
  const asked = [];
  let answer;

  const manifest = (base) => [
    'config:',
    '  contentResolution: [git]',
    '  sources:',
    '    git:',
    '      provider: generic',
    `      server: ${base}`,
    '      contentUrlExpression: "${server}/${owner.id}/raw/${content.path}"',
    'domains:',
    '  sales:',
    '    services:',
    '      orders:',
    '        id: orders',
    '        version: 1.0.0',
    '        artifacts:',
    '          - { type: openapi, path: openapi.yml, version: 0.1.0 }',
    '          - { type: openapi, path: moved.yml, version: 0.1.0 }',
    '',
  ].join('\n');

  async function start(capability, allowedDomains) {
    const started = startServer(['--node-ipc']);
    started.connection.onRequest('zenwave/credential', (params) => {
      asked.push({ capability, params });
      return answer(params);
    });
    await started.connection.sendRequest('initialize', {
      processId: process.pid,
      rootUri: null,
      capabilities: {},
      initializationOptions: {
        zenwave: { projectManifestUri: manifestUri, ...(allowedDomains ? { allowedDomains } : {}), ...(capability ? { clientCapabilities: { credentialRequest: true } } : {}) },
      },
    });
    await started.connection.sendNotification('initialized', {});
    return started;
  }

  before(async () => {
    elsewhere = createServer((request, response) => {
      elsewhereHeaders.push({ ...request.headers });
      response.writeHead(200, { 'content-type': 'text/plain' });
      response.end('moved: true\n');
    });
    await new Promise((resolve) => elsewhere.listen(0, '127.0.0.1', resolve));
    elsewhereOrigin = `http://127.0.0.1:${elsewhere.address().port}`;
    http = createServer((request, response) => {
      if (request.url === '/arch/.zenwave-manifest.yml') {
        response.writeHead(200);
        response.end(manifest(origin));
        return;
      }
      contentRequests.push({ url: request.url, key: request.headers['x-test-key'] ?? null });
      if (request.headers['x-test-key'] !== TOKEN) {
        response.writeHead(401);
        response.end('unauthorised');
      } else if (request.url === '/orders/raw/moved.yml') {
        response.writeHead(302, { location: `${elsewhereOrigin}/landing.yml` });
        response.end();
      } else {
        response.writeHead(200);
        response.end('openapi: 3.0.0\n');
      }
    });
    await new Promise((resolve) => http.listen(0, '127.0.0.1', resolve));
    origin = `http://127.0.0.1:${http.address().port}`;
    manifestUri = `${origin}/arch/.zenwave-manifest.yml`;
    server = await start(true);
    plainServer = await start(false);
  });

  after(() => {
    for (const started of [server, plainServer]) if (started && started.child.exitCode === null) started.child.kill();
    http.close();
    elsewhere.close();
  });

  const read = (started, uri) => started.connection.sendRequest('zenwave/readResource', { uri });

  test('without the capability nothing is asked and the refusal stands', async () => {
    answer = () => ({ type: 'HEADER', key: 'x-test-key', value: TOKEN });
    await assert.rejects(read(plainServer, 'zenwave:/orders/0.1.0/openapi.yml'), (error) => error.data.kind === 'resourceUnresolved');
    assert.deepEqual(asked, []);
    assert.ok(contentRequests.every((request) => request.key === null));
  });

  test('a refusal is asked once, retried once with the answer, and the content is returned', async () => {
    answer = () => ({ type: 'HEADER', key: 'x-test-key', value: TOKEN });
    contentRequests.length = 0;
    const content = await read(server, 'zenwave:/orders/0.1.0/openapi.yml');
    assert.equal(content.content, 'openapi: 3.0.0\n');
    assert.deepEqual(asked.map((entry) => entry.params), [
      { uri: `${origin}/orders/raw/openapi.yml`, origin, attempt: 'initial', status: 401 },
    ]);
    const forThis = contentRequests.filter((request) => request.url === '/orders/raw/openapi.yml');
    assert.deepEqual(forThis.map((request) => request.key), [null, TOKEN]);
    // The session keeps the content, not the question.
    await read(server, 'zenwave:/orders/0.1.0/openapi.yml');
    assert.equal(asked.length, 1);
  });

  test('a redirect to another origin does not carry the credential', async () => {
    asked.length = 0;
    answer = () => ({ type: 'HEADER', key: 'x-test-key', value: TOKEN });
    const content = await read(server, 'zenwave:/orders/0.1.0/moved.yml');
    assert.equal(content.content, 'moved: true\n');
    assert.equal(elsewhereHeaders.length, 1);
    assert.equal(elsewhereHeaders[0]['x-test-key'], undefined);
    assert.deepEqual(asked.map((entry) => entry.params.origin), [origin]);
  });
  // spec:flows/project-spec#ps-r10
  test('a private address of the spec block of a project is asked about, and the answer stays out of the response', async () => {
    asked.length = 0;
    contentRequests.length = 0;
    answer = () => ({ type: 'HEADER', key: 'x-test-key', value: TOKEN });
    const folder = mkdtempSync(join(tmpdir(), 'zenwave-spec-'));
    let started;
    try {
      mkdirSync(join(folder, 'docs'));
      writeFileSync(join(folder, 'docs/project.md'), `---\nspec:\n  - from: ${origin}/api\n    openapi: openapi.yml\n---\n# Shop\n`);
      started = await start(true, ['127.0.0.1']);
      const project = await started.connection.sendRequest('zenwave/projectFiles', { textDocument: { uri: pathToFileURL(join(folder, 'docs/project.md')).href } });
      assert.deepEqual(project.files.map((file) => file.uri), [`${origin}/api/openapi.yml`]);
      assert.ok(!JSON.stringify(project).includes(TOKEN));
      assert.deepEqual(asked.map((entry) => entry.params), [{ uri: `${origin}/api/openapi.yml`, origin, attempt: 'initial', status: 401 }]);
      assert.deepEqual(contentRequests.filter((request) => request.url === '/api/openapi.yml').map((request) => request.key), [null, TOKEN]);
    } finally {
      started?.child.kill();
      rmSync(folder, { recursive: true, force: true });
    }
  });
});

describe('zenwave/credential declined or refused (AR-R6, AR-R7)', { timeout: 120_000 }, () => {
  const TOKEN = 'tok-b41d0e55';
  let http;
  let origin;
  let server;
  const asked = [];
  let answer = () => null;

  before(async () => {
    http = createServer((request, response) => {
      if (request.url === '/arch/.zenwave-manifest.yml') {
        response.writeHead(200);
        response.end([
          'config:', '  contentResolution: [git]', '  sources:', '    git:', '      provider: generic',
          `      server: ${origin}`, '      contentUrlExpression: "${server}/${owner.id}/raw/${content.path}?private_token=' + TOKEN + '"',
          'domains:', '  sales:', '    services:', '      orders:', '        id: orders', '        version: 1.0.0',
          '        artifacts:', '          - { type: openapi, path: openapi.yml, version: 0.1.0 }', '',
        ].join('\n'));
        return;
      }
      response.writeHead(403);
      response.end(`forbidden ${request.url}`);
    });
    await new Promise((resolve) => http.listen(0, '127.0.0.1', resolve));
    origin = `http://127.0.0.1:${http.address().port}`;
    server = startServer(['--node-ipc']);
    server.connection.onRequest('zenwave/credential', (params) => {
      asked.push(params);
      return answer(params);
    });
    await server.connection.sendRequest('initialize', {
      processId: process.pid,
      rootUri: null,
      capabilities: {},
      initializationOptions: { zenwave: { projectManifestUri: `${origin}/arch/.zenwave-manifest.yml`, clientCapabilities: { credentialRequest: true } } },
    });
    await server.connection.sendNotification('initialized', {});
  });

  after(() => {
    if (server.child.exitCode === null) server.child.kill();
    http.close();
  });

  const read = () => server.connection.sendRequest('zenwave/readResource', { uri: 'zenwave:/orders/0.1.0/openapi.yml' });

  test('a null answer lists the candidate as refused, without a credential in the error', async () => {
    answer = () => null;
    await assert.rejects(read(), (error) => {
      assert.equal(error.data.kind, 'resourceUnresolved');
      assert.match(error.data.candidates[0].message, /^refused/);
      assert.ok(!JSON.stringify(error).includes(TOKEN), JSON.stringify(error));
      return true;
    });
    assert.deepEqual(asked.map((params) => params.attempt), ['initial']);
  });

  test('a credential that is refused again is asked about once more with attempt rejected', async () => {
    asked.length = 0;
    const secret = 'wrong-91ab77c0';
    answer = () => ({ type: 'QUERY', key: 'access', value: secret });
    await assert.rejects(read(), (error) => {
      assert.ok(!JSON.stringify(error).includes(secret), JSON.stringify(error));
      return true;
    });
    assert.deepEqual(asked.map((params) => params.attempt), ['initial', 'rejected']);
    assert.equal(asked[1].status, 403);
  });
});

describe('A workspace-resolved entry answers with its file: URI (AR-R4)', { timeout: 120_000 }, () => {
  let server;
  let dir;

  before(async () => {
    dir = mkdtempSync(join(tmpdir(), 'zenwave-resources-'));
    mkdirSync(join(dir, 'orders'));
    writeFileSync(join(dir, 'orders', 'openapi.yml'), 'openapi: 3.0.0\n');
    writeFileSync(join(dir, 'zenwave-architecture.yml'), [
      'config:',
      '  contentResolution: [workspace]',
      '  sources:',
      '    workspace:',
      '      basePathExpression: "${service.id}"',
      'domains:',
      '  sales:',
      '    services:',
      '      orders:',
      '        id: orders',
      '        artifacts:',
      '          - { type: openapi, path: openapi.yml, version: 0.1.0 }',
      '          - { type: openapi, path: absent.yml, version: 0.1.0 }',
      '',
    ].join('\n'));
    server = startServer(['--node-ipc']);
    await server.connection.sendRequest('initialize', {
      processId: process.pid,
      rootUri: null,
      capabilities: {},
      initializationOptions: { zenwave: { projectManifestUri: pathToFileURL(join(dir, 'zenwave-architecture.yml')).href } },
    });
    await server.connection.sendNotification('initialized', {});
  });

  after(() => {
    if (server.child.exitCode === null) server.child.kill();
  });

  test('stat names the workspace source and the file', async () => {
    const info = await server.connection.sendRequest('zenwave/statResource', { uri: 'zenwave:/orders/0.1.0/openapi.yml' });
    assert.equal(info.source.kind, 'workspace');
    assert.equal(info.source.fileUri, pathToFileURL(join(dir, 'orders', 'openapi.yml')).href);
    const content = await server.connection.sendRequest('zenwave/readResource', { uri: 'zenwave:/orders/0.1.0/openapi.yml' });
    assert.equal(content.content, 'openapi: 3.0.0\n');
  });

  test('a file that is not there lists the file URL tried', async () => {
    await assert.rejects(
      server.connection.sendRequest('zenwave/readResource', { uri: 'zenwave:/orders/0.1.0/absent.yml' }),
      (error) => {
        assert.equal(error.data.kind, 'resourceUnresolved');
        assert.deepEqual(error.data.candidates.map((candidate) => candidate.source), ['workspace']);
        assert.ok(error.data.candidates[0].url.endsWith('/orders/absent.yml'), JSON.stringify(error.data));
        return true;
      },
    );
  });

  test('the local manifest is not served under the scheme', async () => {
    await assert.rejects(
      server.connection.sendRequest('zenwave/readResource', { uri: 'zenwave:/.zenwave-manifest.yml' }),
      (error) => error.data.kind === 'resourceNotDeclared',
    );
  });
});

describe('The server reads the imports of a zenwave: document itself (AR-R9, AR-R8, LVR-R15)', { timeout: 120_000 }, () => {
  let http;
  let server;
  let origin;
  const requests = [];
  const flow = [
    '@import("../../outside.zdl")',
    'systems {',
    '    @zdl("orders/model.zdl")',
    '    Orders {',
    '        service OrderService {',
    '            commands: createOrder',
    '        }',
    '    }',
    '}',
    '',
    'flow CheckoutFlow {',
    '    start CheckoutStarted {',
    '    }',
    '',
    '    when CheckoutStarted do createOrder {',
    '        service Orders.OrderService',
    '        emits OrderCreated',
    '    }',
    '',
    '    end {',
    '        completed: OrderCreated',
    '    }',
    '}',
    '',
  ].join('\n');
  const recursiveOpenApi = "openapi: 3.0.0\ncomponents:\n  schemas:\n    A:\n      $ref: '#/components/schemas/A'\n";
  const flowUri = 'zenwave:/flows/0.1.0/checkout.zfl';
  const zdlUri = 'zenwave:/flows/0.1.0/orders/model.zdl';
  const openapiUri = 'zenwave:/flows/0.1.0/openapi.yml';

  before(async () => {
    http = createServer((request, response) => {
      requests.push(request.url);
      const bodies = {
        '/arch/.zenwave-manifest.yml': [
          'config:',
          '  contentResolution: [git]',
          '  sources:',
          '    git:',
          '      provider: generic',
          `      server: ${origin}`,
          '      contentUrlExpression: "${server}/${owner.id}/raw/${content.path}"',
          'domains:',
          '  sales:',
          '    services:',
          '      flows:',
          '        id: flows',
          '        version: 1.0.0',
          '        artifacts:',
          '          - { type: zfl, path: checkout.zfl, version: 0.1.0 }',
          '          - { type: openapi, path: openapi.yml, version: 0.1.0 }',
          '',
        ].join('\n'),
        '/flows/raw/checkout.zfl': flow,
        '/flows/raw/orders/model.zdl': 'entity Order {\n    total Integer\n',
        '/flows/raw/openapi.yml': recursiveOpenApi,
      };
      if (request.url in bodies) {
        response.writeHead(200, { 'content-type': 'text/plain' });
        response.end(bodies[request.url]);
      } else {
        response.writeHead(404);
        response.end('nope');
      }
    });
    await new Promise((resolve) => http.listen(0, '127.0.0.1', resolve));
    origin = `http://127.0.0.1:${http.address().port}`;
    server = startServer(['--node-ipc']);
    await server.connection.sendRequest('initialize', {
      processId: process.pid,
      rootUri: null,
      capabilities: {},
      initializationOptions: { zenwave: { projectManifestUri: `${origin}/arch/.zenwave-manifest.yml` } },
    });
    await server.connection.sendNotification('initialized', {});
  });

  after(() => {
    if (server.child.exitCode === null) server.child.kill();
    http.close();
  });

  test('a remote flow importing a remote ZDL gives the ZDL diagnostics, read by the server', async () => {
    const { content } = await server.connection.sendRequest('zenwave/readResource', { uri: flowUri });
    assert.equal(content, flow);
    await server.connection.sendNotification('textDocument/didOpen', {
      textDocument: { uri: flowUri, languageId: 'zfl', version: 1, text: content },
    });
    const zdl = await within(30, server.diagnosticsFor(zdlUri), 'the imported ZDL diagnostics');
    assert.ok(zdl.some((diagnostic) => diagnostic.severity === 1), JSON.stringify(zdl));
    // The document's own diagnostics are published first, then again with the problems of its imports.
    let withImports = await within(30, server.diagnosticsFor(flowUri), 'the flow diagnostics');
    while (!withImports.some((diagnostic) => diagnostic.code === 'import-not-declared')) {
      withImports = await within(30, server.diagnosticsFor(flowUri), 'the flow diagnostics with its import problems');
    }
    const refused = withImports.filter((diagnostic) => diagnostic.code === 'import-not-declared');
    assert.equal(refused.length, 1, JSON.stringify(withImports));
    assert.equal(refused[0].range.start.line, 0, 'the diagnostic is on the import');
    assert.equal(requests.filter((url) => url === '/flows/raw/orders/model.zdl').length, 1);
    assert.ok(!requests.some((url) => url.includes('outside')), 'nothing outside the owner was requested');
  });

  test('hierarchy and preview work for the open zenwave: document, the hierarchy drawing on the imported ZDL', async () => {
    const hierarchy = await within(30, server.connection.sendRequest('zenwave/hierarchy', { uri: flowUri }), 'hierarchy');
    assert.ok(JSON.stringify(hierarchy).includes(`"uri":"${zdlUri}"`), JSON.stringify(hierarchy).slice(0, 400));
    const preview = await within(30, server.connection.sendRequest('zenwave/preview', { textDocument: { uri: flowUri } }), 'preview');
    assert.ok(Object.keys(preview).length > 0);
  });

  test('an OpenAPI under the scheme is never processed, and a recursive one does not stall the server', async () => {
    const before = requests.length;
    await server.connection.sendNotification('textDocument/didOpen', {
      textDocument: { uri: openapiUri, languageId: 'yaml', version: 1, text: recursiveOpenApi },
    });
    const hierarchy = await within(10, server.connection.sendRequest('zenwave/hierarchy', { uri: openapiUri }), 'hierarchy of the OpenAPI');
    assert.deepEqual(hierarchy, []);
    const flowHierarchy = await within(10, server.connection.sendRequest('zenwave/hierarchy', { uri: flowUri }), 'hierarchy of the flow');
    assert.ok(flowHierarchy.length > 0);
    assert.equal(requests.length, before, 'opening it requested nothing: ' + requests.slice(before));
  });
});

describe('Node entry point forked without transport arguments', { timeout: 120_000 }, () => {
  test('defaults to IPC', async () => {
    const server = startServer([]);
    try {
      const result = await server.connection.sendRequest('initialize', initializeParams());
      assert.deepEqual(result.capabilities.experimental.customRequests, EXPECTED_CUSTOM_REQUESTS);
      await server.connection.sendRequest('shutdown');
      await server.connection.sendNotification('exit');
      assert.equal(await server.exited, 0, server.stderr());
    } finally {
      if (server.child.exitCode === null) server.child.kill();
    }
  });
});

describe('Plugin catalogue (MP-R16) over Node IPC', { timeout: 120_000 }, () => {
  const scriptsUri = 'file:///workspace/scripts.zw';
  const scriptsText = [
    'config {',
    '    title "Orders scripts"',
    '    basePackage "io.example.orders"',
    '    plugins {',
    '        ZDLToOpenAPIPlugin {',
    '            targetFile "./openapi.yml"',
    '        }',
    '        TeamOwnPlugin {',
    '            maxDepth 3',
    '        }',
    '    }',
    '}',
    '',
  ].join('\n');
  const shippedSummary = 'Generates a draft OpenAPI definitions from your ZDL entities and services.';
  const catalogue = (summary, extra = {}) => ({
    source: 'Test SDK',
    version: '9.9',
    ...extra,
    plugins: summary === null ? [] : [{ name: 'ZDLToOpenAPIPlugin', configClassName: 'x.ZDLToOpenAPIPlugin', summary }],
  });
  let server;

  async function start(initializationOptions) {
    server = startServer(['--node-ipc']);
    await server.connection.sendRequest('initialize', { processId: process.pid, rootUri: null, capabilities: {}, initializationOptions });
    await server.connection.sendNotification('initialized', {});
    await server.connection.sendNotification('textDocument/didOpen', {
      textDocument: { uri: scriptsUri, languageId: 'zw', version: 1, text: scriptsText },
    });
  }

  async function page() {
    const preview = await server.connection.sendRequest('zenwave/preview', { textDocument: { uri: scriptsUri } });
    assert.equal(preview.defaultRepresentationId, 'configuration');
    assert.deepEqual(preview.representations.map(({ id, title, format }) => ({ id, title, format })), [
      { id: 'configuration', title: 'Plugin configuration', format: 'MARKDOWN' },
    ]);
    return preview.representations[0].content;
  }

  afterEach(() => {
    if (server?.child.exitCode === null) server.child.kill();
  });

  test('a .zw page is described by the server\'s own copy of the catalogue', async () => {
    await start(undefined);
    const content = await page();
    assert.ok(content.includes('### ZDLToOpenAPIPlugin'), content);
    assert.ok(content.includes(shippedSummary), content);
    assert.ok(content.includes('### TeamOwnPlugin'), content);
  });

  test('a catalogue in initializationOptions replaces it, tolerating unknown fields', async () => {
    await start({ pluginCatalogue: catalogue('Summary from the client', { somethingNew: { a: [1] } }) });
    const content = await page();
    assert.ok(content.includes('Summary from the client'), content);
    assert.ok(!content.includes(shippedSummary), content);
  });

  test('a notification replaces it for the next preview; a malformed one keeps the previous and is logged', async () => {
    await start({});
    assert.ok((await page()).includes(shippedSummary));

    await server.connection.sendNotification('zenwave/pluginCatalogue', { catalogue: catalogue('First replacement') });
    assert.ok((await page()).includes('First replacement'));
    await server.connection.sendNotification('zenwave/pluginCatalogue', { catalogue: catalogue('Second replacement') });
    const second = await page();
    assert.ok(second.includes('Second replacement') && !second.includes('First replacement'), second);

    await server.connection.sendNotification('zenwave/pluginCatalogue', { catalogue: { plugins: 'nope' } });
    await server.connection.sendNotification('zenwave/pluginCatalogue', { catalogue: 'text' });
    await server.connection.sendNotification('zenwave/pluginCatalogue', {});
    assert.ok((await page()).includes('Second replacement'));
    assert.ok(server.logs.length >= 1 && server.logs.every((log) => log.type === 2 && log.message.includes('plugin catalogue')), JSON.stringify(server.logs));
  });

  test('a plugin missing from the replacement shows without a description', async () => {
    await start({ pluginCatalogue: catalogue(null) });
    const content = await page();
    assert.ok(content.includes('### ZDLToOpenAPIPlugin') && content.includes('targetFile'), content);
    assert.ok(!content.includes(shippedSummary), content);
  });

  test('a malformed catalogue in initializationOptions never fails initialisation', async () => {
    await start({ pluginCatalogue: 'not a catalogue' });
    assert.ok((await page()).includes(shippedSummary));
    assert.ok(server.logs.some((log) => log.message.includes('plugin catalogue')));
  });
});

describe('zenwave/dossier (DOS-R23, DOS-R24) over Node IPC', { timeout: 120_000 }, () => {
  let server;
  let root;

  before(async () => {
    // A copy of Arcadia whose folders have spaces and accents. The same test is in ZenwaveLspWireTest.
    root = mkdtempSync(join(tmpdir(), 'dossier español '));
    cpSync(new URL('./fixtures/arcadia-dossier', import.meta.url), root, { recursive: true });
    server = startServer(['--node-ipc']);
    await server.connection.sendRequest('initialize', {
      processId: process.pid, rootUri: null, capabilities: {},
      workspaceFolders: [{ uri: uri('arcadia-editions-architecture'), name: 'architecture' }],
    });
    await server.connection.sendNotification('initialized', {});
  });

  after(() => {
    if (server.child.exitCode === null) server.child.kill();
    rmSync(root, { recursive: true, force: true });
  });

  // As VS Code writes it: `file:///c%3A/...`, percent-encoded.
  const uri = (path) => pathToFileURL(join(root, path)).href.replace(/^file:\/\/\/([A-Za-z]):/, (_, drive) => `file:///${drive.toLowerCase()}%3A`);
  const file = 'arcadia-editions-architecture/arcadia.dossier.json';
  const ask = (params) => server.connection.sendRequest('zenwave/dossier', { textDocument: { uri: uri(file) }, ...params });

  test('finds the files, answers each action and keeps nothing', async () => {
    const answer = await ask({ selection: { preset: 'architects' }, date: '2026-12-24' });
    const api = ['orders-checkout', 'catalog-inventory', 'payments-processing', 'fulfillment-shipping', 'notifications-consumer', 'catalog-products'];
    assert.deepEqual(answer.sources.map((source) => source.path), [
      'use-cases/place-an-order.md', 'use-cases/put-a-product-on-sale.md', 'business-flows/place-order-flow.zfl',
      ...api.map((name) => `../arcadia-editions-modulith-api/${name}-domain-model.zdl`),
    ]);
    for (const source of answer.sources) assert.ok(existsSync(fileURLToPath(source.uri)), source.uri);
    assert.deepEqual(answer.outline.problems.filter(({ kind }) => kind !== 'UNREACHED'), []);
    assert.ok(answer.document.content.includes('startOrderCheckout'));

    const id = 'use-cases/place-an-order.md';
    const checked = await ask({ document: false, action: { check: { id, checked: false } } });
    assert.ok(!('document' in checked));
    const useCase = (result) => result.outline.parts.find((part) => part.id === 'useCases').children.find((node) => node.id === id);
    assert.equal(useCase(checked).checked, false);
    assert.equal(useCase(await ask({ document: false })).checked, true, 'the file does not exist: the default');
    assert.equal(useCase(await ask({ document: false, selection: checked.selection })).checked, false);
  });

  // The same test is in ZenwaveLspWireTest.
  test('it says what changed since another version, that the client read', async () => {
    const answer = await ask({ selection: { preset: 'architects' } });
    const files = answer.sources.map(({ path, uri }) => ({ path, text: readFileSync(fileURLToPath(uri), 'utf8') }));
    const compared = (more) => ask({ selection: { preset: 'architects' }, since: { label: 'v1.0', ...more } });
    const same = await compared({ files });
    assert.match(same.document.content, /## Changes since `v1\.0`\s+No changes in the use cases/);
    const zdl = '../arcadia-editions-modulith-api/orders-checkout-domain-model.zdl';
    const old = files.map((file) => (file.path === zdl ? { ...file, text: file.text.replace('startOrderCheckout(', 'beginOrderCheckout(') } : file));
    const changed = await compared({ files: old });
    assert.match(changed.document.content, /- Removed: `beginOrderCheckout`/);
    assert.ok(JSON.stringify(changed.outline).includes('"change":"NEW"'));
    const missing = await compared({ files: files.filter((file) => file.path !== zdl), missing: [zdl] });
    assert.ok(missing.document.content.includes(`there is no \`v1.0\` for: \`${zdl}\``));
    const invalid = await requestFailure(server, 'zenwave/dossier', { textDocument: { uri: uri(file) }, since: { label: 'v1.0' } });
    assert.equal(invalid.code, INVALID_PARAMS);
    assert.equal(invalid.message, 'since.files must be an array');
  });

  test('a use case that is open and was never saved is there', async () => {
    const added = uri('arcadia-editions-architecture/use-cases/a new one.md');
    await server.connection.sendNotification('textDocument/didOpen', {
      textDocument: { uri: added, languageId: 'markdown', version: 1, text: '# A new one\n' },
    });
    assert.ok((await ask({ document: false })).sources.some((source) => source.path === 'use-cases/a new one.md'));
    await server.connection.sendNotification('textDocument/didClose', { textDocument: { uri: added } });
    assert.ok(!(await ask({ document: false })).sources.some((source) => source.path === 'use-cases/a new one.md'));
  });

  test('a file or a selection that cannot be read is an error with its reason', async () => {
    writeFileSync(join(root, file), '{ not json');
    const unreadable = await requestFailure(server, 'zenwave/dossier', { textDocument: { uri: uri(file) } });
    assert.equal(unreadable.code, REQUEST_FAILED);
    assert.equal(unreadable.data.kind, 'documentUnreadable');
    const invalid = await requestFailure(server, 'zenwave/dossier', { textDocument: { uri: uri(file) }, selection: { version: 2 } });
    assert.equal(invalid.code, INVALID_PARAMS);
    assert.match(invalid.message, /version 2/);
    assert.equal((await requestFailure(server, 'zenwave/dossier', {})).message, 'textDocument.uri is required');
    const deep = await requestFailure(server, 'zenwave/dossier', { textDocument: { uri: uri(file) }, selection: JSON.parse('{"items":['.repeat(1500) + ']}'.repeat(1500)) });
    assert.equal(deep.code, INVALID_PARAMS);
    assert.match(deep.message, /more than 200 levels/);
  });

  // The same test is in ZenwaveLspWireTest.
  test('a folder with # in its name, a link to a folder above and a link with another case', async () => {
    const write = (path, text) => {
      mkdirSync(join(root, path, '..'), { recursive: true });
      writeFileSync(join(root, path), text);
    };
    const windows = process.platform === 'win32';
    const ws = 'arcadia-editions-architecture/c#';
    const zfl = (zdl) => `systems {\n  @zdl("${zdl}") Shop { service OrderService for (Order) { commands: createOrder } }\n}\nflow BuyFlow {\n  @actor(C) start Buy { code String }\n  when Buy do createOrder { service Shop.OrderService emits OrderCreated }\n  end { completed: OrderCreated }\n}\n`;
    write(`${ws}/flows/buy#1.zfl`, zfl('../models/orders.zdl'));
    write(`${ws}/flows/other.zfl`, zfl(windows ? '../Models/ORDERS.zdl' : '../models/orders.zdl').replace('BuyFlow', 'OtherFlow'));
    write(`${ws}/models/orders.zdl`, '@aggregate entity Order { code String }\nservice OrderService for (Order) { createOrder(Order) Order withEvents OrderCreated }\nevent OrderCreated { code String }\n');
    write(`${ws}/secret.txt`, 'secret');
    write(`${ws}/a.dossier.json`, '\uFEFF{"preset":"architects"}');
    symlinkSync(join(root, ws), join(root, ws, 'loop'), 'junction');
    const there = (name, params) => server.connection.sendRequest('zenwave/dossier', { textDocument: { uri: uri(`${ws}/${name}`) }, document: false, ...params });
    const paths = (answer) => answer.sources.map((source) => source.path).filter((path) => !path.startsWith('..'));

    const saved = await there('a.dossier.json');
    assert.equal(saved.selection.preset, 'architects');
    assert.deepEqual(paths(saved), ['flows/buy#1.zfl', 'flows/other.zfl', 'models/orders.zdl']);
    assert.deepEqual(saved.outline.problems.filter(({ kind }) => kind !== 'UNREACHED'), []);
    assert.equal((await there('new.dossier.json')).selection.preset, 'stakeholders');
    const secret = await there('a.dossier.json', { selection: { files: ['secret.txt#a.md'] } });
    assert.deepEqual(secret.outline.problems.filter(({ kind }) => kind !== 'UNREACHED').map((problem) => problem.message), ['the file does not exist']);
    if (windows) {
      const other = await server.connection.sendRequest('zenwave/dossier', { textDocument: { uri: uri(`${ws}/new.dossier.json`).replace('arcadia-editions-architecture', 'Arcadia-Editions-Architecture') } });
      assert.deepEqual(paths(other), paths(saved));
    }
    rmSync(join(root, ws), { recursive: true, force: true });
  });
});

describe('Reference index (NAV-R20) over Node IPC', { timeout: 120_000 }, () => {
  const ordersZdl = [
    'entity Order {',
    '    total Integer',
    '}',
    '',
    'service OrderService for (Order) {',
    '    createOrder(Order) Order',
    '    cancelOrder(id) Order',
    '}',
    '',
  ].join('\n');
  const checkoutZfl = [
    'systems {',
    '    @zdl("orders/model.zdl")',
    '    Orders {',
    '        service OrderService {',
    '            commands: createOrder',
    '        }',
    '    }',
    '}',
    '',
    'flow CheckoutFlow {',
    '    @actor(Customer)',
    '    start CheckoutStarted {',
    '    }',
    '',
    '    when CheckoutStarted do createOrder {',
    '        service Orders.OrderService',
    '        emits OrderCreated',
    '    }',
    '}',
    '',
  ].join('\n');
  let server;
  let root;

  const write = (relative, text) => {
    const file = join(root, relative);
    mkdirSync(join(file, '..'), { recursive: true });
    writeFileSync(file, text);
    return pathToFileURL(file).href;
  };

  async function start(capabilities = {}) {
    root = mkdtempSync(join(tmpdir(), 'zenwave-index-'));
    write('orders/model.zdl', ordersZdl);
    write('checkout.zfl', checkoutZfl);
    write('.claude/skills/other.zfl', checkoutZfl);
    write('node_modules/pkg/other.zfl', checkoutZfl);
    server = startServer(['--node-ipc']);
    await server.connection.sendRequest('initialize', {
      processId: process.pid,
      rootUri: null,
      workspaceFolders: [{ uri: pathToFileURL(root).href, name: 'ws' }],
      capabilities,
    });
    await server.connection.sendNotification('initialized', {});
  }

  async function indexReady() {
    for (let attempt = 0; attempt < 600; attempt++) {
      const status = await server.connection.sendRequest('zenwave/indexStatus', {});
      if (status.state === 'ready') return status;
      await new Promise((resolve) => setTimeout(resolve, 20));
    }
    assert.fail('the index never became ready');
  }

  async function usesOfCreateOrder(zdlUri) {
    const locations = await server.connection.sendRequest('textDocument/references', {
      textDocument: { uri: zdlUri },
      position: { line: 5, character: 6 },
      context: { includeDeclaration: false },
    });
    return locations.map((location) => location.uri);
  }

  afterEach(() => {
    if (server?.child.exitCode === null) server.child.kill();
  });

  test('references include the uses in a closed file indexed in the background', async () => {
    await start();
    const status = await indexReady();
    assert.equal(status.files, 2, 'dot-directories and node_modules are skipped: ' + JSON.stringify(status));
    assert.equal(status.partial, false);
    const zdlUri = pathToFileURL(join(root, 'orders/model.zdl')).href;
    await server.connection.sendNotification('textDocument/didOpen', {
      textDocument: { uri: zdlUri, languageId: 'zdl', version: 1, text: ordersZdl },
    });

    assert.deepEqual(await usesOfCreateOrder(zdlUri), [pathToFileURL(join(root, 'checkout.zfl')).href]);
    const symbol = await server.connection.sendRequest('zenwave/symbolAt', { textDocument: { uri: zdlUri }, position: { line: 5, character: 6 } });
    const reverse = await server.connection.sendRequest('zenwave/reverseReferences', { uri: zdlUri, semanticId: symbol.semanticId });
    assert.deepEqual(reverse.map((target) => target.uri), [pathToFileURL(join(root, 'checkout.zfl')).href]);
  });

  test('closing a document keeps its uses; a file deleted or created on disk is followed', async () => {
    await start();
    await indexReady();
    const zdlUri = pathToFileURL(join(root, 'orders/model.zdl')).href;
    const flowUri = pathToFileURL(join(root, 'checkout.zfl')).href;
    await server.connection.sendNotification('textDocument/didOpen', {
      textDocument: { uri: zdlUri, languageId: 'zdl', version: 1, text: ordersZdl },
    });
    await server.connection.sendNotification('textDocument/didOpen', {
      textDocument: { uri: flowUri, languageId: 'zfl', version: 1, text: checkoutZfl },
    });
    await server.connection.sendNotification('textDocument/didClose', { textDocument: { uri: flowUri } });
    assert.deepEqual(await usesOfCreateOrder(zdlUri), [flowUri]);

    const secondUri = write('second.zfl', checkoutZfl);
    await server.connection.sendNotification('workspace/didChangeWatchedFiles', { changes: [{ uri: secondUri, type: 1 }] });
    await indexReady();
    assert.deepEqual((await usesOfCreateOrder(zdlUri)).sort(), [flowUri, secondUri].sort());

    rmSync(join(root, 'checkout.zfl'));
    await server.connection.sendNotification('workspace/didChangeWatchedFiles', { changes: [{ uri: flowUri, type: 3 }] });
    assert.deepEqual(await usesOfCreateOrder(zdlUri), [secondUri]);
  });
});

// EM-R12. The same test is in ZenwaveLspWireTest.kt.
describe('Event models', { timeout: 60_000 }, () => {
  const zdlText = [
    'config { id "urn:acme:shop" }',
    '@aggregate',
    'entity Order { sku String }',
    'input OrderInput { sku String }',
    'service OrderService for (Order) {',
    '    placeOrder(OrderInput) Order withEvents OrderPlaced',
    '}',
    'event OrderPlaced { sku String }',
    '',
  ].join('\n');
  // Two fences, the second one with a command that the ZDL lacks.
  const modelText = ['placeOrder', 'placeOrders'].map((command) =>
    `## With ${command}\n\n\`\`\`mermaid\neventmodeling\n\ntf 01 ui Customer.Form\ntf 02 cmd Shop.${command}\ntf 03 evt Shop.OrderPlaced\n\`\`\`\n`).join('\n');
  const lineOf = (command) => modelText.split('\n').indexOf(`tf 02 cmd Shop.${command}`);
  // As VS Code writes it: `file:///c%3A/...`, percent-encoded.
  const uriOf = (path) => pathToFileURL(path).href.replace(/^file:\/\/\/([A-Za-z]):\//, (_, drive) => `file:///${drive.toLowerCase()}%3A/`);
  let server;
  let root;

  afterEach(() => {
    if (server?.child.exitCode === null) server.child.kill();
    rmSync(root, { recursive: true, force: true });
  });

  test('one in Markdown is checked again when it or a ZDL changes, and its diagnostics go with its fences', async () => {
    root = mkdtempSync(join(tmpdir(), 'event models español'));
    const workspace = join(root, 'my shop');
    mkdirSync(join(workspace, 'my models'), { recursive: true });
    const zdlPath = join(workspace, 'my models', 'shop.zdl');
    writeFileSync(zdlPath, zdlText);
    server = startServer(['--node-ipc']);
    const { connection } = server;
    await connection.sendRequest('initialize', {
      processId: process.pid,
      rootUri: null,
      workspaceFolders: [{ uri: uriOf(workspace), name: 'shop' }],
      capabilities: {},
    });
    const open = (uri, languageId, text) => connection.sendNotification('textDocument/didOpen', { textDocument: { uri, languageId, version: 1, text } });
    const change = (uri, version, text) => connection.sendNotification('textDocument/didChange', { textDocument: { uri, version }, contentChanges: [{ text }] });
    const errors = (list) => list.filter((it) => it.severity === 1).map((it) => `${it.source} ${it.code} ${it.range.start.line}`);
    const until = async (uri, wanted) => {
      for (;;) {
        const found = await within(20, server.diagnosticsFor(uri), 'the check of the event model');
        if (wanted(found)) return found;
      }
    };
    const missing = (command) => (found) => JSON.stringify(errors(found)) === JSON.stringify([`zenwave em.command-missing ${lineOf(command)}`]);
    const model = uriOf(join(workspace, 'order a piece.md'));
    const zdl = uriOf(zdlPath);

    await open(model, 'markdown', modelText);
    await until(model, missing('placeOrders'));

    await open(zdl, 'zdl', zdlText);
    await change(zdl, 2, zdlText.replace('placeOrder(', 'placeOrders('));
    await until(model, missing('placeOrder'));
    await connection.sendNotification('textDocument/didClose', { textDocument: { uri: zdl } });
    await until(model, missing('placeOrders'));
    writeFileSync(zdlPath, zdlText.replace('urn:acme:shop', 'urn:acme:other'));
    await connection.sendNotification('workspace/didChangeWatchedFiles', { changes: [{ uri: zdl, type: 2 }] });
    await until(model, (found) => errors(found).some((it) => it.includes('em.module-missing')));

    const textDocument = { uri: model };
    assert.equal(await connection.sendRequest('textDocument/hover', { textDocument, position: { line: lineOf('placeOrders'), character: 14 } }), null);
    assert.deepEqual(await connection.sendRequest('textDocument/documentSymbol', { textDocument }), []);
    await change(model, 2, '# Order\n');
    await until(model, (found) => found.length === 0);

    // Outside the workspace: the files are those of its own folder.
    writeFileSync(join(root, 'shop.zdl'), zdlText);
    const outside = uriOf(join(root, 'outside.md'));
    await open(outside, 'markdown', modelText);
    await until(outside, missing('placeOrders'));
  });

  // NAV-R17. The same test is in ZenwaveLspWireTest.
  test('a ZDL that goes to another screen than an event model says so, with its quick fix', async () => {
    root = mkdtempSync(join(tmpdir(), 'conflicts español '));
    const shop = [
      'config { id "urn:acme:shop" }',
      '@aggregate entity Order { sku String }',
      '@ui("/orders")',
      'service OrderService for (Order) {',
      '    @get listOrders() Order[]',
      '    @get("/{id}") getOrder(id) Order',
      '    /** \u{1F680} */ placeOrder(Order) Order withEvents OrderPlaced',
      '}',
      'event OrderPlaced { sku String }',
      '',
    ].join('\n');
    const event = (view) => `# Order\n\n\`\`\`mermaid\neventmodeling\n\ntf 01 ui Customer.Form\ntf 02 cmd Shop.placeOrder\ntf 03 evt Shop.OrderPlaced\ntf 04 rmo Shop.${view}\ntf 05 ui Customer.After\n\`\`\`\n`;
    mkdirSync(join(root, 'my flows'));
    const modelPath = join(root, 'my flows', 'order.md');
    writeFileSync(modelPath, event('listOrders'));
    writeFileSync(join(root, 'shop.zdl'), shop);
    server = startServer(['--node-ipc']);
    const { connection } = server;
    const { capabilities } = await connection.sendRequest('initialize', { processId: process.pid, rootUri: null, workspaceFolders: [{ uri: uriOf(root), name: 'shop' }], capabilities: {} });
    assert.ok(capabilities.codeActionProvider);
    const uri = uriOf(join(root, 'shop.zdl'));
    const conflicts = (list) => list.filter((it) => it.code === 'nav.destination-conflict');
    const until = async (count) => {
      for (;;) {
        const found = conflicts(await within(20, server.diagnosticsFor(uri), 'the check of the ZDL'));
        if (found.length === count) return found;
      }
    };
    await connection.sendNotification('textDocument/didOpen', { textDocument: { uri, languageId: 'zdl', version: 1, text: shop } });
    const [conflict] = await until(1);
    assert.equal(conflict.source, 'zenwave');
    assert.equal(conflict.severity, 2);
    assert.equal(shop.split('\n')[conflict.range.start.line].slice(conflict.range.start.character, conflict.range.end.character), 'placeOrder');
    assert.equal(fileURLToPath(conflict.relatedInformation[0].location.uri).toLowerCase(), modelPath.toLowerCase());

    // Solved on disk, and back.
    const changed = () => connection.sendNotification('workspace/didChangeWatchedFiles', { changes: [{ uri: uriOf(modelPath), type: 2 }] });
    writeFileSync(modelPath, event('getOrder'));
    await changed();
    await until(0);
    writeFileSync(modelPath, event('listOrders'));
    await changed();
    await until(1);

    const ask = () => connection.sendRequest('textDocument/codeAction', { textDocument: { uri }, range: conflict.range, context: { diagnostics: [conflict] } });
    const [fix] = await ask();
    assert.equal(fix.kind, 'quickfix');
    assert.equal(fix.diagnostics[0].code, 'nav.destination-conflict');
    const [edit] = fix.edit.changes[uri];
    await connection.sendNotification('textDocument/didChange', { textDocument: { uri, version: 2 }, contentChanges: [{ range: edit.range, text: edit.newText }] });
    await until(0);
    assert.deepEqual(await ask(), []);
  });

  // NAV-R13. The same test is in ZenwaveLspWireTest.
  test('the navigation map of a folder has its event models and the ZDLs, open or on disk', async () => {
    root = mkdtempSync(join(tmpdir(), 'navigation map español '));
    const write = (path, text) => {
      mkdirSync(join(root, path, '..'), { recursive: true });
      writeFileSync(join(root, path), text);
    };
    write('my models/shop.zdl', zdlText);
    write('diseño #1/order a piece.md', modelText);
    write('diseño #1/áside.mmd', 'eventmodeling\n\ntf 01 ui Clerk.Desk\ntf 02 cmd Shop.placeOrder\n');
    write('diseño #1/copies/order.md', modelText);
    write('diseño #1/README.md', '# Nothing\n');
    write('README.md', '# Nothing\n');
    server = startServer(['--node-ipc']);
    const { connection } = server;
    await connection.sendRequest('initialize', { processId: process.pid, rootUri: null, workspaceFolders: [{ uri: uriOf(root), name: 'shop' }], capabilities: {} });
    const model = uriOf(join(root, 'diseño #1', 'order a piece.md'));
    const ask = (uri = model) => connection.sendRequest('zenwave/navigationMap', { textDocument: { uri } });

    const answer = await ask();
    assert.deepEqual(Object.keys(answer), ['graph', 'mermaid', 'problems']);
    assert.deepEqual(answer.problems, []);
    assert.deepEqual(answer.graph.screens.map((it) => it.id), ['Customer.Form', 'Clerk.Desk']);
    assert.deepEqual(answer.graph.files.map((it) => fileURLToPath(it.file).slice(fileURLToPath(uriOf(root)).length + 1).replaceAll('\\', '/')), ['diseño #1/order a piece.md', 'diseño #1/áside.mmd']);
    const action = answer.graph.actions.find((it) => it.name === 'placeOrder');
    assert.equal(readFileSync(fileURLToPath(action.zdl.file), 'utf8').split('\n')[action.zdl.line - 1].trim(), 'placeOrder(OrderInput) Order withEvents OrderPlaced');
    assert.equal(answer.graph.actions.find((it) => it.name === 'placeOrders').zdl, null, 'a null is there');
    assert.match(answer.mermaid, /^flowchart LR\n/);

    const open = (uri, languageId, text) => connection.sendNotification('textDocument/didOpen', { textDocument: { uri, languageId, version: 1, text } });
    await open(uriOf(join(root, 'my models', 'shop.zdl')), 'zdl', zdlText.replace('placeOrder(', 'placeOrders('));
    await open(model, 'markdown', modelText.replaceAll('Customer.Form', 'Customer.Basket'));
    const edited = await ask();
    assert.deepEqual(edited.graph.screens.map((it) => it.id), ['Customer.Basket', 'Clerk.Desk']);
    assert.deepEqual(edited.graph.actions.filter((it) => it.isInZdl).map((it) => it.name), ['placeOrders']);

    for (const [uri, kind] of [[uriOf(join(root, 'README.md')), 'unsupportedDocument'], [uriOf(join(root, 'my models', 'shop.zdl')), 'unsupportedDocument'], [uriOf(join(root, 'gone.mmd')), 'documentNotFound']]) {
      const failure = await requestFailure(server, 'zenwave/navigationMap', { textDocument: { uri } });
      assert.equal(failure.code, REQUEST_FAILED);
      assert.equal(failure.data.kind, kind);
      assert.ok(failure.message.startsWith(uri), failure.message);
    }
    const invalid = await requestFailure(server, 'zenwave/navigationMap', { textDocument: { uri: model }, candidates: 'a.md' });
    assert.equal(invalid.code, INVALID_PARAMS);
    assert.equal(invalid.message, 'candidates must be an array of strings');
  });
});
