import assert from 'node:assert/strict';
import test from 'node:test';
import { registerHooks } from 'node:module';

// Exercise the host command boundary independently of browser geometry and rendering.
const modules = {
  '../layout/index.ts': 'createLayout createScrollTracking observeShortChapter',
  '../widgets/index.ts': 'createWidgets',
  './chapter-dom.ts': 'initializeInitialContent appendChapter removeChapter',
  '../media/index.ts': 'createPlayer',
  '../widgets/snippets.ts': 'executeSourceScript',
};
const hook = registerHooks({ resolve(id, ctx, next) {
  if (!ctx.parentURL?.endsWith('/create-reader.ts') || !Object.hasOwn(modules, id)) return next(id, ctx);
  const source = modules[id].split(' ').map(name =>
    'export const ' + name + ' = (...args) => globalThis.readerServices.' + name + '(...args);').join('\n');
  return { url: 'data:text/javascript,' + encodeURIComponent(source), shortCircuit: true };
} });
const { createReader } = await import('../src/runtime/create-reader.ts');
hook.deregister();

async function mount(t, options = {}) {
  const calls = [];
  const commands = {};
  const record = (name, result) => (...args) => { calls.push([name, ...args]); return result; };
  const chapter = { getAttribute: () => '42', scrollIntoView: record('scroll') };
  const root = { querySelectorAll: () => [chapter] };
  root.ownerDocument = { defaultView: {}, querySelector: () => root };
  const layout = { enabled: false, configure: record('configure'), moveBy: record('move', false),
    seekUnit: record('unit'), seekPercent: record('percent'), reflow: record('reflow'),
    prepareSilentTurn: record('prepare'), finishSilentTurn: record('finish'), revealElement: record('reveal', true),
    dispose: record('layout.dispose') };
  const tracking = Object.fromEntries(['configure','dispose','resetChapterTracking','setLoadingNext','setNoMoreChapters']
    .map(name => [name, record('tracking.' + name)]));
  globalThis.readerServices = { createLayout: () => layout, createScrollTracking: () => tracking,
    createWidgets: () => ({ refresh: record('refresh'), dispose: record('widgets.dispose') }),
    initializeInitialContent: record('initialize'), observeShortChapter: () => record('observer.dispose'),
    appendChapter: (...args) => { args.at(-1)(); return true; }, removeChapter: record('remove', true),
    createPlayer: () => Object.fromEntries(['playHls','playDash','playDirect','playIframe','dispose'].map(n => [n,record(n)])) };
  t.after(() => { delete globalThis.readerServices; });
  const config = { mode: 'reader', chapter: { id: '42' }, runtime: { infinite: false },
    scrollTracking: {}, markShortChapterAsRead: true, ...options };
  const host = { config, start: ([init]) => init(), onCommand: (name, fn) => { commands[name] = fn; },
    emit: record('event'), dispose: record('host.dispose') };
  const api = createReader({ root, host, config });
  await api.ready;
  return { api, calls, commands, layout, chapter };
}

test('reader commands validate wire values, reveal the right chapter and roll back blocked curl turns', async t => {
  const { api, calls, commands: c, layout, chapter } = await mount(t);
  for (const [name, value] of [['layout.move',{delta:2}],['layout.prepareTurn',{delta:0}],
    ['layout.seekUnit',{unitIndex:Infinity}],['layout.finishTurn',{commit:1}],['chapter.reveal',{}],
    ['layout.configure',{}],['chapter.setLoadingNext',null],['chapter.setNoMore',{}],['scrollTracking.configure',{}]]) {
    assert.throws(() => c[name](value), TypeError, name);
  }
  assert.equal(c['chapter.reveal']({chapterId:'missing'}), false);
  assert.equal(c['chapter.reveal']({chapterId:'42'}), true);
  assert.deepEqual(calls.at(-1), ['scroll',{behavior:'auto',block:'start'}]);
  assert.equal(c['layout.prepareTurn']({delta:1}), false);
  layout.enabled = true;
  c['chapter.reveal']({chapterId:'42'});
  assert.deepEqual(calls.at(-1), ['reveal',chapter]);
  assert.equal(c['layout.prepareTurn']({delta:-1}), false);
  assert.deepEqual(calls.slice(-3), [['prepare',false],['move',-1,'instant'],['finish',false,false]]);
  c['layout.finishTurn']({commit:true});
  c['layout.move']({delta:1});
  c['layout.seekUnit']({unitIndex:3});
  c['layout.seekPercent']({percent:70});
  c['layout.reflow']();
  assert.deepEqual(calls.slice(-5), [['finish',false,true],['move',1],['unit',3],['percent',70],['reflow']]);
  const cfg = { enabled:true,spread:'single',direction:'ltr',vertical:false,infinite:false,threshold:.9,chapterId:'42' };
  c['layout.configure'](cfg);
  assert.deepEqual(calls.at(-1), ['configure',cfg]);
  const scroll = { infiniteScrollEnabled:true, loadThreshold:90, doneThreshold:99 };
  c['scrollTracking.configure'](scroll);
  c['chapter.resetTracking']();
  c['chapter.setLoadingNext']({loading:true});
  c['chapter.setNoMore']({value:false});
  assert.deepEqual(calls.slice(-4), [['tracking.configure',scroll],['tracking.resetChapterTracking'],
    ['tracking.setLoadingNext',true],['tracking.setNoMoreChapters',false]]);
  assert.equal(c['chapter.append']({}), true);
  assert.deepEqual(calls.at(-1), ['refresh']);
  assert.equal(c['chapter.remove']({}), true);
  api.dispose();
  assert.deepEqual(calls.slice(-5).map(call => call[0]), ['tracking.dispose','widgets.dispose','observer.dispose','layout.dispose','host.dispose']);
});

test('direct startup selects the engine and routes invalid media to the mode-specific event', async t => {
  for (const [type, method] of [['mpd','playDash'],['m3u8','playHls'],['iframe','playIframe'],['video-file','playDirect']]) {
    const { calls } = await mount(t, { mode:'download', player:{ mode:'download',video:{direct:true,url:'/v',type} } });
    assert.deepEqual(calls.at(-1).slice(0,2), [method,'/v']);
  }
  for (const mode of ['download','reader']) {
    for (const [url,message] of [['','Direct video config is missing its URL'],['/v','Direct video config has an unsupported type']]) {
      const { calls } = await mount(t, { mode, player:{mode,video:{direct:true,url,type:'other'}} });
      await new Promise(resolve => setImmediate(resolve));
      assert.deepEqual(calls.at(-1), mode === 'download'
        ? ['event','media.download.error',{code:'direct_playback_failed',message}] : ['event','reader.error',{message}]);
    }
  }
});

test('ready rejects on startup failure and reports it through the mode-specific channel', async () => {
  for (const mode of ['reader', 'download']) {
    const root = { ownerDocument: { defaultView: {} } };
    const events = [];
    const config = { mode, player: { mode } };
    const host = { config, start: () => Promise.reject(new Error('startup failed')),
      emit: (...args) => events.push(args) };
    const api = createReader({ root, host, config });
    await assert.rejects(api.ready, /startup failed/);
    assert.deepEqual(events, [mode === 'download'
      ? ['media.download.error', { code: 'runtime_initialization_failed', message: 'startup failed' }]
      : ['reader.error', { message: 'startup failed' }]]);
  }
});
