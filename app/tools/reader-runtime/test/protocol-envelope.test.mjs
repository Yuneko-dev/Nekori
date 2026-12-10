import assert from 'node:assert/strict';
import test from 'node:test';
import { parseEnvelope } from '../src/protocol/envelope.ts';

const documentId = 'document-1';

test('accepts a versioned event for the active document', () => {
  const envelope = parseEnvelope({
    protocolVersion: 1,
    documentId,
    kind: 'event',
    method: 'selection.changed',
    payload: { name: 'selection.change' },
  }, documentId);

  assert.equal(envelope.kind, 'event');
  assert.equal(envelope.documentId, documentId);
});

test('rejects messages from a stale document', () => {
  assert.throws(
    () => parseEnvelope({
      protocolVersion: 1,
      documentId: 'old-document',
      kind: 'event',
    }, documentId),
    /document/i,
  );
});

test('rejects unsupported protocol versions and malformed envelopes', () => {
  assert.throws(
    () => parseEnvelope({ protocolVersion: 2, documentId, kind: 'ready' }, documentId),
    /version/i,
  );
  assert.throws(() => parseEnvelope('{broken', documentId), /JSON/i);
  assert.throws(() => parseEnvelope({ protocolVersion: 1, documentId, kind: 'eval' }, documentId));
});

test('serialized bridge messages preserve opaque request IDs and error details', () => {
  const requestId = '9223372036854775807';
  for (const body of [
    { kind: 'boot' }, { kind: 'ready' },
    { kind: 'command', requestId, method: 'chapter.reveal', payload: { chapterId: requestId } },
    { kind: 'result', requestId, payload: false },
    { kind: 'result', requestId, error: { code: 'cancelled', message: 'Reader closed' } },
    { kind: 'cancel', requestId },
  ]) {
    const message = { protocolVersion: 1, documentId, ...body };
    assert.deepEqual(parseEnvelope(JSON.stringify(message), documentId), message);
  }
});

test('rejects malformed routing and error fields before dispatch', () => {
  for (const kind of ['command', 'result', 'cancel']) {
    for (const requestId of [undefined, '', 7]) {
      assert.throws(() => parseEnvelope({ protocolVersion: 1, documentId, kind, requestId }, documentId), /requestId/);
    }
  }
  for (const kind of ['command', 'event']) {
    assert.throws(() => parseEnvelope({ protocolVersion: 1, documentId, requestId: '1', kind }, documentId), /method/);
  }
  for (const error of [null, [], { message: 'failed' }, { code: 'failed', message: 1 }]) {
    assert.throws(() => parseEnvelope({ protocolVersion: 1, documentId, kind: 'result', requestId: '1', error }, documentId), /Result error/);
  }
  for (const raw of ['null', '[]', '42']) {
    assert.throws(() => parseEnvelope(raw, documentId), /object/);
  }
});
