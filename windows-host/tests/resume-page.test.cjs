const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");
const source = fs.readFileSync(path.resolve(__dirname, "../LoopbackPlayer.cs"), "utf8");
const logic = source.slice(source.indexOf("let requested ="), source.indexOf("} catch (_) { send('error'"));
function setup(start, vod = true) {
  const handlers = {}, events = [], seeks = [];
  let duration = 0, position = 0, now = 0;
  const sandbox = { vod, performance: { now: () => now },
    player: { getDuration: () => duration, getCurrentTime: () => position, seek: p => seeks.push(p), addEventListener: (e, f) => handlers[e] = f },
    Twitch: { Player: { READY: "ready", PLAYING: "playing", PAUSE: "pause", ENDED: "ended" } },
    send: (e, value) => events.push([e, value?.positionMs]), setInterval: () => {} };
  vm.runInNewContext(logic.replace("{{seconds}}", String(start)), sandbox);
  handlers.ready(); events.length = 0;
  return { events, seeks, fire: k => handlers[k](), tick: () => sandbox.thystReport(),
    update: (d, p, t) => { duration=d; position=p; now=t; } };
}
{
  const c = setup(30); c.fire("playing"); c.tick(); assert.deepEqual(c.seeks, []);
  c.update(90, 2, 1_000); c.tick(); c.tick(); assert.deepEqual(c.seeks, [30]);
  c.update(90, 30, 2_000); c.tick(); assert.deepEqual(c.events.at(-1), ["position", 30_000]);
}
{
  const c = setup(30); c.update(90, 6, 90_000); c.tick();
  assert.deepEqual(c.events, []); c.fire("playing");
  c.update(90, 6, 105_001); c.tick(); c.tick(); c.fire("ended");
  assert.equal(c.events.filter(([e])=>e==="resume-unavailable").length, 1);
  assert.equal(c.events.some(([e])=>e==="position"), false);
}
{
  // After a failed resume, watching on for a minute without a pause counts as the new position.
  const c = setup(30); c.fire("playing"); c.update(90, 6, 15_001); c.tick();
  assert.equal(c.events.at(-1)[0], "resume-unavailable");
  c.update(90, 60, 70_000); c.tick(); c.fire("pause");
  c.update(90, 60, 80_000); c.tick(); c.fire("playing");
  c.update(90, 70, 139_999); c.tick();
  assert.equal(c.events.some(([e])=>e==="position"), false);
  c.update(90, 71, 140_000); c.tick(); assert.deepEqual(c.events.at(-1), ["position", 71_000]);
  assert.deepEqual(c.seeks, []);
}
{
  const c=setup(30); c.fire("playing"); c.update(10, 4, 1_000); c.tick(); c.fire("ended");
  assert.deepEqual(c.seeks, []); assert.equal(c.events.at(-2)[0], "resume-unavailable");
}
{
  const c=setup(0, false); c.fire("playing"); c.update(90, 5, 25_000); c.tick();
  assert.deepEqual(c.events, [["playing", undefined]]);
}
console.log("PASS: delayed metadata, seek timeout, finished archive, and live isolation");
