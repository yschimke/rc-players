// Receives every stream scenario with `:rc-player-edit-stream-js`'s Wasm build, as a page does, and
// checks each document comes out byte for byte as the server published it.
//
//   ./gradlew :rc-player-edit:jvmTest --tests '*RcEditStreamBrowserFixturesTest' \
//     :rc-player-edit-stream-js:wasmEditsDist
//   node --test scripts/rc-edit-stream/replay.test.mjs
//
// RC_EDITS_DIST and RC_EDIT_FIXTURES override the two build directories.
import { test } from "node:test";
import assert from "node:assert/strict";
import { existsSync, readdirSync, readFileSync } from "node:fs";
import { join, resolve } from "node:path";
import { pathToFileURL } from "node:url";

const root = resolve(import.meta.dirname, "../..");
const dist =
  process.env.RC_EDITS_DIST ?? join(root, "rc-player/edit-stream-js/build/wasmEditsDist");
const fixtures =
  process.env.RC_EDIT_FIXTURES ?? join(root, "rc-player/edit/build/edit-stream-fixtures");

const stream = await import(pathToFileURL(join(dist, "rcEdits.mjs")).href);

const messages = (dir) =>
  readdirSync(dir)
    .filter((f) => f.endsWith(".frame"))
    .map((f) => Number(f.slice(0, -6)))
    .sort((a, b) => a - b);

const frame = (scenario, n) => new Uint8Array(readFileSync(join(fixtures, scenario, `${n}.frame`)));

const scenarios = readdirSync(fixtures);

test("there are scenarios to replay", () => {
  assert.ok(scenarios.length >= 5, `${scenarios.length} scenarios in ${fixtures}`);
});

for (const scenario of scenarios) {
  test(`${scenario} receives exactly each published document`, () => {
    const dir = join(fixtures, scenario);
    let frameBytes = 0;
    let documentBytes = 0;
    let versions = 0;
    let micros = 0;
    for (const n of messages(dir)) {
      const message = frame(scenario, n);
      const expectedFile = join(dir, `${n}.rc`);
      const started = process.hrtime.bigint();
      const next = stream.rcStreamReceive(scenario, message);
      micros += Number(process.hrtime.bigint() - started) / 1000;
      if (!existsSync(expectedFile)) {
        assert.equal(next, null, `${scenario}/${n} makes no version`);
        continue;
      }
      const expected = new Uint8Array(readFileSync(expectedFile));
      assert.notEqual(next, null, `${scenario}/${n}: ${stream.rcStreamLastError()}`);
      assert.deepEqual(next, expected, `${scenario}/${n}`);
      stream.rcStreamShown(scenario);
      versions++;
      if (versions > 1) {
        frameBytes += message.length;
        documentBytes += expected.length;
      }
    }
    // A one-way stream: the page has nothing to send back.
    assert.equal(stream.rcStreamUpstream(scenario), null);
    stream.rcStreamClose(scenario);
    console.log(
      `${scenario}: ${versions} versions, ${frameBytes} frame bytes for ${documentBytes} ` +
        `document bytes, ${(micros / versions).toFixed(1)} µs a version`,
    );
  });
}

test("after a lost frame nothing applies until the next keyframe", () => {
  const [first] = scenarios;
  const dir = join(fixtures, first);
  const all = messages(dir);
  // Start, then the first version; frame 2 is lost.
  assert.equal(stream.rcStreamReceive("lossy", frame(first, 0)), null);
  assert.notEqual(stream.rcStreamReceive("lossy", frame(first, 1)), null);
  let recovered = -1;
  for (const n of all.slice(3)) {
    const next = stream.rcStreamReceive("lossy", frame(first, n));
    if (next == null) continue;
    assert.deepEqual(next, new Uint8Array(readFileSync(join(dir, `${n}.rc`))), `${first}/${n}`);
    recovered = n;
    break;
  }
  assert.ok(recovered > 3, `recovered at ${recovered}`);
  stream.rcStreamClose("lossy");
});

test("a malformed frame is reported", () => {
  assert.equal(stream.rcStreamReceive("bad", new Uint8Array([0x03, 0x01])), null);
  assert.match(stream.rcStreamLastError(), /.+/);
  stream.rcStreamClose("bad");
});
