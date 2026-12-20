import assert from 'node:assert/strict';
import test from 'node:test';
import { ScreenShareService } from '../src/screen-share.mjs';
import { createSleepGuardServer } from '../src/server.mjs';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

const data = Buffer.from([255,216,1,2,255,217]).toString('base64');
test('screen capture needs opt-in fresh unlocked device; claims once, no stale return', () => {
  let now = 100000;
  const s = new ScreenShareService(() => now);
  assert.equal(s.request('codex').ok, false);
  s.poll({enabled:true, available:true});
  assert.equal(s.request('intruder').error, 'invalid_viewer');
  const r = s.request('codex');
  assert.equal(r.ok, true);
  assert.equal(s.request('claude').error, 'capture_busy');
  assert.equal(s.upload({id:r.id,data}).ok, false);
  assert.equal(s.poll({enabled:true,available:true}).request.id, r.id);
  assert.equal(s.poll({enabled:true,available:true}).request, null);
  assert.equal(s.upload({id:r.id,data:'not jpeg'}).ok, false);
  assert.equal(s.upload({id:r.id,data}).ok, true);
  assert.equal(s.upload({id:r.id,data}).ok, false);
  assert.equal(s.result(r.id).data, data);
  now += 16000;
  assert.equal(s.request('codex').ok, false);
  now += 60000;
  assert.equal(s.result(r.id).ok, false);
});
test('disabling or locking cancels requests and uploaded images', () => {
  const s = new ScreenShareService();
  s.poll({enabled:true,available:true});
  let r = s.request('claude');
  s.poll({enabled:true,available:true});
  s.upload({id:r.id,data});
  s.poll({enabled:false,available:false});
  assert.equal(s.result(r.id).ok, false);
  s.poll({enabled:true,available:true});
  r = s.request('agy');
  s.poll({enabled:true,available:false,reason:'keyguard_locked'});
  assert.equal(s.result(r.id).state, 'failed');
  assert.equal(s.result(r.id).error, 'keyguard_locked');
  assert.equal(s.upload({id:r.id,data}).ok, false);
});
test('request expiry, image limits and Android errors', () => {
  let now = 1;
  const s = new ScreenShareService(() => now);
  s.poll({enabled:true,available:true});
  const r = s.request('codex');
  s.poll({enabled:true,available:true});
  assert.equal(s.upload({id:r.id,data:'A'.repeat(2800001)}).error, 'invalid_image');
  assert.equal(s.upload({id:r.id,error:'android_screenshot_error_6'}).ok, true);
  assert.equal(s.result(r.id).state,'failed');
  now += 26000;
  assert.equal(s.result(r.id).ok,false);
});
test('HTTP auth separation and real MCP request/poll/upload/image pipeline', async () => {
  const dir = await mkdtemp(join(tmpdir(),'screen-test-'));
  const c = {dataDir:dir, publicBaseUrl:'http://127.0.0.1',androidDeviceToken:'a'.repeat(32),codexControlToken:'c'.repeat(32),ownerApprovalCode:'o'.repeat(32)};
  const {server} = await createSleepGuardServer(c);
  await new Promise(r=>server.listen(0,'127.0.0.1',r));
  const url = 'http://127.0.0.1:'+server.address().port;
  const post = (path,body,token) => fetch(url+path,{method:'POST',headers:{authorization:'Bearer '+token,'content-type':'application/json'},body:JSON.stringify(body)});
  try {
    assert.equal((await post('/api/device/screen/poll',{},c.codexControlToken)).status,401);
    assert.equal((await post('/api/control/screen/request',{},c.androidDeviceToken)).status,401);
    await post('/api/device/screen/poll',{enabled:true,available:true},c.androidDeviceToken);
    const pending = post('/mcp',{jsonrpc:'2.0',id:1,method:'tools/call',params:{name:'get_phone_screen',arguments:{viewer:'codex'}}},c.codexControlToken);
    let request;
    for(let i=0;i<30&&!request;i++) {
      await new Promise(r=>setTimeout(r,20));
      request = (await (await post('/api/device/screen/poll',{enabled:true,available:true},c.androidDeviceToken)).json()).request;
    }
    assert.ok(request);
    const upload = await post('/api/device/screen/result',{id:request.id,data},c.androidDeviceToken);
    assert.equal(upload.status,200);
    const reply = await (await pending).json();
    assert.equal(reply.result.content[1].type,'image');
    assert.equal(reply.result.content[1].data,data);
    const second = await (await fetch(url+'/api/control/screen/result/'+request.id,{headers:{authorization:'Bearer '+c.codexControlToken}})).json();
    assert.equal(second.ok,false);
  } finally { server.closeAllConnections(); await new Promise(r=>server.close(r)); await rm(dir,{recursive:true,force:true}); }
});
test('phone actions ride the screen queue and accept done results', async () => {
  const s = new ScreenShareService();
  assert.equal((await s.act('claude', {type:'tap', x:2, y:0})).isError, true);
  s.poll({enabled:true, available:true});
  const pending = s.act('claude', {type:'tap', x:0.5, y:0.25});
  const got = s.poll({enabled:true, available:true}).request;
  assert.equal(got.kind, 'action');
  assert.deepEqual(got.action, {type:'tap', x:0.5, y:0.25});
  assert.equal(s.upload({id:got.id, data}).ok, false);
  assert.equal(s.upload({id:got.id, done:true}).ok, true);
  const out = await pending;
  assert.notEqual(out.isError, true);
  s.close();
});

test('look + do: numbered list, refs resolve to points, stale refs refused, steps stop on failure', async () => {
  const s = new ScreenShareService();
  const ui = { width: 1000, height: 2000, app: '微信', pkg: 'com.tencent.mm', elements: [
    { r: 'button', t: '返回', b: [0, 0, 100, 100], f: 'k' },
    { r: 'input', t: '', b: [0, 1800, 800, 1900], f: 'kf' },
    { r: 'button', t: '发送', b: [800, 1800, 1000, 1900], f: 'k' },
  ] };
  const phone = async (answer) => {
    for (let i = 0; i < 50; i++) {
      await new Promise(r => setTimeout(r, 20));
      const p = s.poll({ enabled: true, available: true });
      if (p.request) return [p.request, s.upload({ id: p.request.id, done: true, ui, ...answer(p.request) })];
    }
  };
  s.poll({ enabled: true, available: true });
  let [req, up] = await Promise.all([phone(() => ({ results: [] })), s.look('claude', {})]).then(([a, b]) => [a[0], b]);
  assert.equal(req.kind, 'steps'); assert.equal(req.steps.length, 0); assert.equal(req.image, false);
  assert.match(up.content[0].text, /3 按钮「发送」\(可点\) @0\.900,0\.925/);
  assert.equal(up.content.length, 1);
  let sent;
  const out = await Promise.all([phone(r => { sent = r.steps; return { results: [{ ok: true }, { ok: false, note: '找不到' }] }; }),
    s.doSteps('claude', { actions: [{ tap: 3 }, { tap_text: '确定' }, { key: 'back' }] })]);
  assert.deepEqual([sent[0].type, sent[0].x, sent[0].y], ['tap', 0.9, 0.925]);
  assert.equal(out[1].isError, true);
  assert.match(out[1].content[0].text, /第3步 按 back：没做/);
  const stale = await Promise.all([phone(() => ({ results: [] })), s.doSteps('claude', { actions: [{ tap: 9 }] })]);
  assert.equal(stale[0][0].steps.length, 0);
  assert.match(stale[1].content[0].text, /编号 9 不在/);
  const bad = await s.doSteps('claude', { actions: [{ fly: 1 }] });
  assert.match(bad.content[0].text, /不认识/);
  s.close();
});

test('helper: keep valid view IDs on numbered actions only; ignore malformed metadata', async () => {
  const s = new ScreenShareService();
  const ui = { width: 500, height: 800, window_class: 'example.MainActivity', elements: [
    { r: 'input', t: '', b: [0, 50, 300, 100], view_id: 'example:id/search' },
    { r: 'button', t: 'go', b: [310, 50, 390, 100], view_id: 'example:id/go' },
    { r: 'text', t: 'test', b: [0, 0, 100, 20], view_id: 'example:id/foo\nspoof' }
  ] };
  const poll = () => s.poll({ enabled: true, available: true }).request;
  poll();
  const first = s.look('codex', {});
  const request = poll();
  s.upload({ id: request.id, done: true, ui, results: [] });
  const text = (await first).content[0].text;
  assert.match(text, /窗口：example.MainActivity/);
  assert.match(text, /example:id\/search/);
  assert.doesNotMatch(text, /spoof/);
  const pending = s.doSteps('codex', { actions: [{ type: 'hi', ref: 1 }, { tap: 2 },
    { long_press: 2 }, { tap: [0.1, 0.2] }, { tap: 3 }] });
  const next = poll();
  assert.deepEqual(next.steps.map(x => x.view_id), ['example:id/search', 'example:id/go', 'example:id/go', undefined, undefined]);
  s.upload({ id: next.id, done: true, ui, results: next.steps.map(() => ({ ok: true })) });
  await pending;
  s.close();
});

test('stale heartbeat is not a lock; late errors still reach the waiter, never late images', () => {
  let now = 100000;
  const s = new ScreenShareService(() => now);
  const ready = {enabled:true, available:true};
  s.poll(ready);
  const {id} = s.request('codex');
  s.poll(ready);
  assert.ok(s.upload({id,stage:'access_capture'}).ok);
  assert.ok(s.upload({id,stage:'shizuku_capture'}).ok);
  assert.equal(s.result(id).state,'capturing');
  now += 15000;
  assert.equal(s.status().reason, 'heartbeat_stale');
  assert.equal(s.upload({id,data}).error,'heartbeat_stale');
  assert.ok(s.upload({id,error:'shizuku_frame_timeout'}).ok);
  s.poll({enabled:true,available:false,reason:'screen_off'});
  assert.equal(s.request('codex').reason, 'screen_off');
  assert.equal(s.result(id).error,'shizuku_frame_timeout');
  assert.equal(s.result(id).data,undefined);
  s.poll(ready);
  assert.equal(s.status().reason,'ready');
  s.close();
});

test('stop during capture drops UI and input, returns only a cancellation', async () => {
  const s = new ScreenShareService();
  const ready = {enabled:true,available:true};
  s.poll(ready);
  const pending = s.act('codex',{type:'type_text',text:'private'});
  const {id} = s.poll(ready).request;
  s.poll({enabled:false,available:false});
  assert.equal(s.result(id).action,undefined);
  assert.equal(s.upload({id,done:true}).ok,false);
  const result = await pending;
  assert.equal(result.isError,true);
  assert.deepEqual(JSON.parse(result.content[0].text), {error:'share_stopped'});
  s.close();
});

test('requested image cannot silently succeed without a JPEG; an error completes it once', async () => {
  const s = new ScreenShareService();
  const ready = {enabled:true,available:true};
  s.poll(ready);
  const pending = s.look('codex',{image:true});
  const {id} = s.poll(ready).request;
  const body = {id,done:true,results:[],ui:{width:1,height:1,elements:[]}};
  assert.equal(s.upload(body).error,'invalid_jpeg');
  assert.ok(s.upload({id,error:'projection_frame_unavailable'}).ok);
  assert.equal(s.upload({...body,data}).ok,false);
  assert.match((await pending).content[0].text,/projection_frame_unavailable/);
  s.close();
});

test('next idle poll resolves a lost claim or lost upload, without replaying a request', async () => {
  const s = new ScreenShareService();
  const ready = {enabled:true, available:true, idle:true};
  s.poll(ready);
  for (const started of [false,true]) {
    const pending = s.capture('codex');
    const {id} = s.poll(ready).request;
    if (started) assert.ok(s.upload({id,stage:'shizuku_capture'}).ok);
    assert.equal(s.poll(ready).request, null);
    assert.equal(s.upload({id,data}).ok,false);
    const result = await pending;
    assert.equal(result.isError,true);
    assert.equal(JSON.parse(result.content[0].text).error, started ? 'result_not_received' : 'claim_unconfirmed');
  }
  s.close();
});
