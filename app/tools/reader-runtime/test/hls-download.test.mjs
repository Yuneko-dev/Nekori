import test from 'node:test';
import assert from 'node:assert/strict';
import { downloadHls } from '../src/media/hls-download.ts';

function fixture() {
  const calls = [];
  const handlers = new Map();
  class Hls {
    static Events = new Proxy({}, { get: (_, event) => event });
    on(name, handler) { handlers.set(name, handler); }
    loadSource() {}
    startLoad() {}
    stopLoad() {}
    attachMedia() {}
    pauseBuffering() {}
    destroy() { calls.push('destroy'); }
  }
  const document = {
    defaultView: { setInterval: () => 1, clearInterval: () => calls.push('clear') },
    createElement: () => ({ remove: () => calls.push('remove') }),
    body: { append() {} },
  };
  const sink = {
    ready: format => calls.push(format),
    put: bytes => calls.push([...bytes]),
    progress: (done, total) => calls.push([done, total]),
    commit: () => calls.push('commit'),
  };
  const result = downloadHls({ Hls, document, sink, url: 'video.m3u8', customConfig: {}, debug: false, log() {} });
  return { calls, result, emit: (name, data) => handlers.get(name)(name, data) };
}

test('mapped HLS writes init before media and commits only after buffering', { timeout: 2000 }, async () => {
  const { emit, calls, result } = fixture();
  const frag = { type: 'main', level: 0, sn: 1, initSegment: { data: Uint8Array.of(7) } };
  emit('LEVEL_LOADED', { details: { fragments: [{ gap: true }, frag] } });
  emit('FRAG_DECRYPTED', { frag, payload: Uint8Array.of(8, 9) });
  await new Promise(resolve => setImmediate(resolve));
  assert.deepEqual(calls, ['mp4', [7], [8, 9]]);
  emit('FRAG_BUFFERED', { frag });
  await result;
  assert.deepEqual(calls.slice(3), [[1, 1], 'commit', 'clear', 'destroy', 'remove']);
});

for (const [name, event, data, message] of [
  ['live', 'LEVEL_LOADED', { details: { live: true } }, /Live HLS/],
  ['separate audio', 'MANIFEST_PARSED', { audioTracks: [{ url: 'audio' }] }, /separate audio/],
  ['sample encryption', 'LEVEL_LOADED', { details: { fragments: [{ decryptdata: { method: 'SAMPLE-AES' } }] } }, /SAMPLE-AES/],
]) {
  test('rejects ' + name + ' without opening the sink', async () => {
    const { emit, calls, result } = fixture();
    emit(event, data);
    await assert.rejects(result, message);
    assert.deepEqual(calls, ['clear', 'destroy', 'remove']);
  });
}
