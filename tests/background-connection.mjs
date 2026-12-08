import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import vm from 'node:vm';

const script = await readFile(new URL('../app/src/main/assets/inject.js', import.meta.url), 'utf8');
const alerts = [];
const sockets = [];
let relayClosed = 0;
// 连接存活时长用可拨动的时钟计算。
let now = 1_700_000_000_000;
class ClockDate extends Date { static now() { return now; } }
// 页面通过构造函数拿到真实套接字；壳返回同一实例并补挂监听。
class Socket {
  listeners = new Map();
  onmessage = null;
  constructor(url) { this.url = url; }
  addEventListener(type, fn) {
    if (!this.listeners.has(type)) this.listeners.set(type, []);
    this.listeners.get(type).push(fn);
  }
  dispatch(type, event = {}) {
    for (const fn of this.listeners.get(type) || []) fn.call(this, event);
    if (type === 'message' && typeof this.onmessage === 'function') this.onmessage.call(this, event);
  }
}
const page = {
  Date: ClockDate,
  atob, TextDecoder,
  console: { log() {} },
  setTimeout() {},
  CSS: { escape: value => value },
  history: { state: null, back() { this.state = null; } },
  document: {
    querySelector: () => null,
    querySelectorAll: () => [],
  },
  WebSocket: class {
    constructor(url) { const socket = new Socket(url); sockets.push(socket); return socket; }
  },
  HTMLMediaElement: class {},
  ZCodeNative: {
    notifyTask: (...args) => alerts.push(args),
    relayClosed: () => { relayClosed++; },
  },
};
page.window = page;
vm.runInNewContext(script, page);

const relayUrl = 'wss://zcode.z.ai/api/v1/remote/ws2?token=t&mid=m';
const relay = new page.WebSocket(relayUrl);
let pageCloses = 0;
relay.addEventListener('close', () => { pageCloses++; });
relay.dispatch('close', { code: 1006 });
assert.equal(pageCloses, 1, '页面自己注册的 close 监听照常收到事件');
assert.equal(relayClosed, 0, '尚未建立的连接关闭不上报');

// 启动握手：连接建立后几秒内被页面关闭并重新加载。
relay.dispatch('open');
now += 2_000;
relay.dispatch('close', { code: 1000 });
assert.equal(pageCloses, 2);
assert.equal(relayClosed, 0, '启动时建立后随即关闭的连接不上报');

const stable = new page.WebSocket(relayUrl);
stable.dispatch('open');
now += 15_000;
stable.dispatch('close', { code: 1006 });
assert.equal(relayClosed, 1, '存活达到 15 秒的连接关闭时上报原生层');

const other = new page.WebSocket('wss://zcode.z.ai/api/v1/other');
other.dispatch('open');
now += 15_000;
other.dispatch('close');
assert.equal(relayClosed, 1, '非中继连接关闭不上报');

// 补挂 close 监听后，中继套接字的 message 仍走帧嗅探并原样交给页面。
page.__zcFeed(JSON.stringify({ meta: { taskId: 't', title: '标题' }, activity: { phase: 'running' } }));
const data = Buffer.from('\0' + JSON.stringify({ meta: { taskId: 't', title: '标题' },
  activity: { phase: 'completedSuccess' } })).toString('base64');
let pageMessages = 0;
relay.onmessage = () => { pageMessages++; };
relay.addEventListener('message', () => { pageMessages++; });
relay.dispatch('message', { data: JSON.stringify({ type: 'data', payload: { dataBase64: data } }) });
assert.equal(pageMessages, 2, 'onmessage 与 addEventListener 两种注册方式都收到同一条消息');
assert.deepEqual(alerts.map(args => [args[1], args[4]]), [['任务已完成', 't']], '中继帧嗅探不受影响');

vm.runInNewContext(script, page);
const again = new page.WebSocket(relayUrl);
again.dispatch('open');
now += 15_000;
again.dispatch('close');
assert.equal(relayClosed, 2, '重复注入后，新的中继连接仍只上报一次');
console.log('中继关闭上报（含存活时长过滤）、非中继过滤、帧嗅探与重复注入通过');
