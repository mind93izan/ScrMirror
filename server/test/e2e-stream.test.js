const assert = require('assert');
const http = require('http');
const { WebSocket } = require('ws');
const { server } = require('../src/server');

function waitForJsonMessage(ws, predicate, timeoutMs = 4000) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      cleanup();
      reject(new Error('Timed out waiting for expected JSON message'));
    }, timeoutMs);

    function onMessage(data, isBinary) {
      if (isBinary) return;
      const parsed = JSON.parse(data.toString('utf8'));
      if (predicate(parsed)) {
        cleanup();
        resolve(parsed);
      }
    }

    function cleanup() {
      clearTimeout(timer);
      ws.off('message', onMessage);
    }

    ws.on('message', onMessage);
  });
}

function waitForBinaryFrame(ws, timeoutMs = 4000) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      ws.off('message', onMessage);
      reject(new Error('Timed out waiting for binary frame'));
    }, timeoutMs);

    function onMessage(data, isBinary) {
      if (!isBinary) return;
      clearTimeout(timer);
      ws.off('message', onMessage);
      resolve(Buffer.from(data));
    }

    ws.on('message', onMessage);
  });
}

function httpGet(url) {
  return new Promise((resolve, reject) => {
    http.get(url, (res) => {
      let body = '';
      res.on('data', (chunk) => (body += chunk));
      res.on('end', () => resolve({ statusCode: res.statusCode, body }));
    }).on('error', reject);
  });
}

async function runTests() {
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const port = server.address().port;
  const baseUrl = `http://127.0.0.1:${port}`;
  const wsUrl = `ws://127.0.0.1:${port}/ws`;

  try {
    // 1. Verify HTTP web dashboard & health check
    const health = await httpGet(`${baseUrl}/health`);
    assert.strictEqual(health.statusCode, 200);
    assert.strictEqual(JSON.parse(health.body).status, 'ok');

    const indexHtml = await httpGet(`${baseUrl}/`);
    assert.strictEqual(indexHtml.statusCode, 200);
    assert(indexHtml.body.includes('ScrMirror'));

    // 2. Connect simulated Android child phone
    const deviceWs = new WebSocket(wsUrl);
    await new Promise((resolve) => deviceWs.once('open', resolve));

    const regPromise = waitForJsonMessage(deviceWs, (m) => m.type === 'registered');
    const initialCtrlPromise = waitForJsonMessage(deviceWs, (m) => m.type === 'stream_control');

    deviceWs.send(
      JSON.stringify({
        type: 'register_device',
        deviceId: '882910',
        pin: '2580',
        deviceName: 'HP Adik',
        model: 'Samsung Galaxy A54',
        androidVersion: '14',
        battery: 87,
        charging: false,
        screenOn: true,
        width: 1080,
        height: 2400
      })
    );

    const registered = await regPromise;
    assert.strictEqual(registered.deviceId, '882910');

    const initialCtrl = await initialCtrlPromise;
    assert.strictEqual(initialCtrl.streaming, false, 'Must stay idle when 0 viewers');

    // 3. Reject viewer with wrong PIN
    const badViewerWs = new WebSocket(wsUrl);
    await new Promise((resolve) => badViewerWs.once('open', resolve));
    const errPromise = waitForJsonMessage(badViewerWs, (m) => m.type === 'join_error');
    badViewerWs.send(
      JSON.stringify({ type: 'join_viewer', deviceId: '882910', pin: '0000', supportsH264: true })
    );
    const joinErr = await errPromise;
    assert.strictEqual(joinErr.code, 'INVALID_PIN');
    badViewerWs.close();

    // 4. Connect modern H.264 parent browser -> activates H.264 streaming & requests keyframe
    const viewerWs = new WebSocket(wsUrl);
    await new Promise((resolve) => viewerWs.once('open', resolve));

    const joinedPromise = waitForJsonMessage(viewerWs, (m) => m.type === 'joined');
    const startH264Promise = waitForJsonMessage(
      deviceWs,
      (m) => m.type === 'stream_control' && m.streaming === true && m.codec === 'h264'
    );

    viewerWs.send(
      JSON.stringify({
        type: 'join_viewer',
        deviceId: '882910',
        pin: '2580',
        supportsH264: true,
        supportsE2ee: true
      })
    );

    const joined = await joinedPromise;
    assert.strictEqual(joined.online, true);
    assert.strictEqual(joined.streamConfig.codec, 'h264');
    assert.strictEqual(joined.streamConfig.e2ee, true);

    const startCtrl = await startH264Promise;
    assert.strictEqual(startCtrl.requestKeyframe, true);
    assert.strictEqual(startCtrl.e2ee, true);

    // 5. Android sends E2EE-encrypted H.264 Keyframe (0x81) + Delta (0x82) -> Parent receives exact ciphertext
    const fakeH264Key = Buffer.from([0x81, 0x01, 0x02, 0x03, 0x04, 0x67, 0x42, 0xe0, 0x1f]);
    const keyPromise = waitForBinaryFrame(viewerWs);
    deviceWs.send(fakeH264Key, { binary: true });
    assert((await keyPromise).equals(fakeH264Key), 'E2EE H.264 keyframe must arrive intact');

    const fakeH264Delta = Buffer.from([0x82, 0x05, 0x06, 0x07, 0x08, 0x41, 0x9a, 0x24]);
    const deltaPromise = waitForBinaryFrame(viewerWs);
    deviceWs.send(fakeH264Delta, { binary: true });
    assert((await deltaPromise).equals(fakeH264Delta), 'E2EE H.264 delta frame must arrive intact');

    // 6. Parent switches to HD preset (30 FPS, 1800 kbps)
    const hdCtrlPromise = waitForJsonMessage(
      deviceWs,
      (m) => m.type === 'stream_control' && m.maxWidth === 720 && m.bitrateKbps === 1800
    );
    viewerWs.send(
      JSON.stringify({
        type: 'update_stream_config',
        fps: 30,
        quality: 75,
        maxWidth: 720,
        bitrateKbps: 1800,
        paused: false
      })
    );
    const hdCtrl = await hdCtrlPromise;
    assert.strictEqual(hdCtrl.fps, 30);

    // 6b. Parent enables screen audio -> Android receives audioEnabled:true and streams 0x03 PCM packet
    const audioCtrlPromise = waitForJsonMessage(
      deviceWs,
      (m) => m.type === 'stream_control' && m.audioEnabled === true
    );
    viewerWs.send(JSON.stringify({ type: 'update_stream_config', audioEnabled: true }));
    const audioCtrl = await audioCtrlPromise;
    assert.strictEqual(audioCtrl.audioEnabled, true);

    const fakePcmAudio = Buffer.from([0x83, 0x00, 0x10, 0xff, 0x7f, 0x01, 0x02]);
    const audioPacketPromise = waitForBinaryFrame(viewerWs);
    deviceWs.send(fakePcmAudio, { binary: true });
    assert((await audioPacketPromise).equals(fakePcmAudio), 'E2EE Audio PCM packet must arrive intact');

    // 6b2. Parent sends Remote Guidance Pointer -> Device receives normalized coordinates
    const pointerPromise = waitForJsonMessage(
      deviceWs,
      (m) => m.type === 'parent_command' && m.command === 'pointer'
    );
    viewerWs.send(JSON.stringify({ type: 'parent_command', command: 'pointer', x: 0.42, y: 0.73 }));
    const pointerMsg = await pointerPromise;
    assert.strictEqual(pointerMsg.x, 0.42);
    assert.strictEqual(pointerMsg.y, 0.73);

    // 6c. Parent sends Call Child notice & Rest Lock -> Device receives & acknowledges
    const notifyCmdPromise = waitForJsonMessage(
      deviceWs,
      (m) => m.type === 'parent_command' && m.command === 'notify'
    );
    viewerWs.send(
      JSON.stringify({ type: 'parent_command', command: 'notify', message: 'Makan dulu yuk!' })
    );
    const notifyCmd = await notifyCmdPromise;
    assert.strictEqual(notifyCmd.message, 'Makan dulu yuk!');

    const ackPromise = waitForJsonMessage(viewerWs, (m) => m.type === 'child_ack');
    deviceWs.send(
      JSON.stringify({
        type: 'child_ack',
        event: 'notice_read',
        message: 'Anak menekan Oke',
        restLocked: false
      })
    );
    const ack = await ackPromise;
    assert.strictEqual(ack.event, 'notice_read');

    const lockCmdPromise = waitForJsonMessage(
      deviceWs,
      (m) => m.type === 'parent_command' && m.command === 'lock_rest' && m.enabled === true
    );
    viewerWs.send(
      JSON.stringify({
        type: 'parent_command',
        command: 'lock_rest',
        enabled: true,
        message: 'Waktunya istirahat!'
      })
    );
    await lockCmdPromise;

    // 6d. Device sends Screen Time & Active App telemetry -> Viewer receives it
    const telemetryPromise = waitForJsonMessage(
      viewerWs,
      (m) => m.type === 'device_status' && m.deviceInfo.currentApp === 'YouTube'
    );
    deviceWs.send(
      JSON.stringify({
        type: 'device_telemetry',
        battery: 82,
        charging: false,
        screenOn: true,
        currentApp: 'YouTube',
        topApps: [
          { name: 'YouTube', minutes: 45 },
          { name: 'Roblox', minutes: 30 }
        ],
        restLocked: true
      })
    );
    const telemetryMsg = await telemetryPromise;
    assert.strictEqual(telemetryMsg.deviceInfo.topApps.length, 2);
    assert.strictEqual(telemetryMsg.deviceInfo.restLocked, true);

    // 7. Legacy browser without WebCodecs joins -> room automatically falls back to JPEG
    const legacyViewerWs = new WebSocket(wsUrl);
    await new Promise((resolve) => legacyViewerWs.once('open', resolve));
    const fallbackPromise = waitForJsonMessage(
      deviceWs,
      (m) => m.type === 'stream_control' && m.codec === 'jpeg'
    );
    legacyViewerWs.send(
      JSON.stringify({
        type: 'join_viewer',
        deviceId: '882910',
        pin: '2580',
        supportsH264: false
      })
    );
    const fallbackCtrl = await fallbackPromise;
    assert.strictEqual(fallbackCtrl.codec, 'jpeg');

    // 8. Both viewers close -> Android returns to standby (streaming: false)
    const stopStreamPromise = waitForJsonMessage(
      deviceWs,
      (m) => m.type === 'stream_control' && m.streaming === false
    );
    viewerWs.close();
    legacyViewerWs.close();
    const stopCtrl = await stopStreamPromise;
    assert.strictEqual(stopCtrl.viewerCount, 0);

    deviceWs.close();
    console.log('ALL H.264 & JPEG FALLBACK E2E TESTS PASSED!');
  } finally {
    await new Promise((resolve) => server.close(resolve));
    process.exit(0);
  }
}

runTests().catch((err) => {
  console.error('E2E Test Failed:', err);
  process.exit(1);
});
