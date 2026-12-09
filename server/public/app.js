(() => {
  const FRAME_TYPE_JPEG = 0x00;
  const FRAME_TYPE_H264_KEY = 0x01;
  const FRAME_TYPE_H264_DELTA = 0x02;
  const FRAME_TYPE_AUDIO_PCM = 0x03;

  const PRESETS = {
    eco: { maxWidth: 360, quality: 45, fps: 15, bitrateKbps: 400 },
    balanced: { maxWidth: 540, quality: 60, fps: 24, bitrateKbps: 900 },
    hd: { maxWidth: 720, quality: 75, fps: 30, bitrateKbps: 1800 }
  };

  // Elements
  const loginView = document.getElementById('loginView');
  const viewerView = document.getElementById('viewerView');
  const headerActions = document.getElementById('headerActions');
  const connBadge = document.getElementById('connBadge');
  const btnDisconnect = document.getElementById('btnDisconnect');

  const loginForm = document.getElementById('loginForm');
  const inputDeviceId = document.getElementById('inputDeviceId');
  const inputPin = document.getElementById('inputPin');
  const chkRemember = document.getElementById('chkRemember');
  const loginError = document.getElementById('loginError');
  const btnConnect = document.getElementById('btnConnect');

  const stageContainer = document.getElementById('stageContainer');
  const canvas = document.getElementById('screenCanvas');
  const ctx = canvas.getContext('2d', { alpha: false });
  const stageOverlay = document.getElementById('stageOverlay');
  const overlayText = document.getElementById('overlayText');
  const screenOffBanner = document.getElementById('screenOffBanner');

  const lblDeviceName = document.getElementById('lblDeviceName');
  const lblDeviceModel = document.getElementById('lblDeviceModel');
  const lblDeviceCode = document.getElementById('lblDeviceCode');
  const statBattery = document.getElementById('statBattery');
  const statScreen = document.getElementById('statScreen');
  const statFps = document.getElementById('statFps');
  const statBitrate = document.getElementById('statBitrate');

  const presetButtons = document.querySelectorAll('.preset-btn');
  const rangeFps = document.getElementById('rangeFps');
  const lblFpsTarget = document.getElementById('lblFpsTarget');
  const btnAudio = document.getElementById('btnAudio');
  const btnPause = document.getElementById('btnPause');
  const btnScreenshot = document.getElementById('btnScreenshot');
  const btnFullscreen = document.getElementById('btnFullscreen');

  const inputNoticeMsg = document.getElementById('inputNoticeMsg');
  const btnSendNotice = document.getElementById('btnSendNotice');
  const btnRestLock = document.getElementById('btnRestLock');
  const lblCommandStatus = document.getElementById('lblCommandStatus');
  const lblCurrentApp = document.getElementById('lblCurrentApp');
  const listTopApps = document.getElementById('listTopApps');

  // WebCodecs H.264 & WebCrypto E2EE capability check
  const browserSupportsWebCodecs =
    typeof window.VideoDecoder === 'function' &&
    typeof window.EncodedVideoChunk === 'function';
  const browserSupportsE2ee = Boolean(window.crypto && window.crypto.subtle);

  // State
  let ws = null;
  let credentials = null;
  let e2eeCryptoKey = null;
  let shouldReconnect = false;
  let reconnectTimer = null;
  let pingInterval = null;
  let isPaused = false;
  let isAudioEnabled = false;
  let isRestLocked = false;
  let deviceOnline = false;
  let hasRenderedFrame = false;

  // Web Audio API player for 16kHz mono 16-bit PCM screen audio
  let audioCtx = null;
  let nextAudioPlayTime = 0;

  // JPEG fallback renderer state
  let isRenderingJpeg = false;
  let pendingJpegBlob = null;

  // H.264 WebCodecs decoder state
  let videoDecoder = null;
  let configuredCodecString = null;
  let waitingForH264Keyframe = true;
  let h264TimestampUs = 0;

  // Metrics counters
  let framesThisSecond = 0;
  let bytesThisSecond = 0;

  // Restore saved Device ID or URL query (?device=XXXXXX)
  const params = new URLSearchParams(window.location.search);
  const queryDevice = params.get('device');
  const savedDevice = localStorage.getItem('kidwatch_device_id');
  if (queryDevice) {
    inputDeviceId.value = queryDevice.toUpperCase();
  } else if (savedDevice) {
    inputDeviceId.value = savedDevice;
  }

  function showLoginError(msg) {
    if (!msg) {
      loginError.classList.add('hidden');
      loginError.textContent = '';
      return;
    }
    loginError.textContent = msg;
    loginError.classList.remove('hidden');
  }

  function setBadge(state, label) {
    connBadge.className = 'badge';
    if (state === 'live') {
      connBadge.classList.add('badge-live');
    } else if (state === 'waiting') {
      connBadge.classList.add('badge-waiting');
    } else {
      connBadge.classList.add('badge-offline');
    }
    connBadge.textContent = label;
  }

  function buildWsUrl() {
    const proto = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
    return `${proto}//${window.location.host}/ws`;
  }

  function updateDeviceInfoUI(info) {
    if (!info) return;
    lblDeviceName.textContent = info.deviceName || 'HP Anak';
    lblDeviceModel.textContent = `${info.model || 'Android'} (Android ${info.androidVersion || '-'})`;
    const chargeIcon = info.charging ? ' ⚡' : '';
    statBattery.textContent = `${info.battery ?? '--'}%${chargeIcon}`;
    statScreen.textContent = info.screenOn ? 'Menyala' : 'Terkunci';

    if (info.screenOn === false) {
      screenOffBanner.classList.remove('hidden');
    } else {
      screenOffBanner.classList.add('hidden');
    }

    isRestLocked = Boolean(info.restLocked);
    btnRestLock.textContent = isRestLocked ? 'Buka Kunci Istirahat' : 'Kunci Mode Istirahat';
    btnRestLock.classList.toggle('active', isRestLocked);

    lblCurrentApp.textContent = info.currentApp ? info.currentApp : '-';
    if (Array.isArray(info.topApps) && info.topApps.length > 0) {
      listTopApps.innerHTML = '';
      info.topApps.forEach((app) => {
        const li = document.createElement('li');
        const nameSpan = document.createElement('span');
        nameSpan.textContent = app.name || 'Aplikasi';
        const minSpan = document.createElement('strong');
        minSpan.textContent = `${app.minutes || 0} mnt`;
        li.appendChild(nameSpan);
        li.appendChild(minSpan);
        listTopApps.appendChild(li);
      });
    }
  }

  function syncConfigUI(cfg) {
    if (!cfg) return;
    isPaused = Boolean(cfg.paused);
    isAudioEnabled = Boolean(cfg.audioEnabled);
    rangeFps.value = cfg.fps || 24;
    lblFpsTarget.textContent = `${cfg.fps || 24} FPS`;
    btnPause.textContent = isPaused ? 'Lanjutkan Stream' : 'Jeda Stream';
    btnAudio.textContent = isAudioEnabled ? 'Suara: Aktif' : 'Suara: Mati';

    presetButtons.forEach((btn) => {
      const p = PRESETS[btn.dataset.preset];
      const matches = p && p.maxWidth === cfg.maxWidth;
      btn.classList.toggle('active', Boolean(matches));
    });

    if (isPaused) {
      stageOverlay.classList.remove('hidden');
      overlayText.textContent =
        'Stream dijeda (kuota HP anak hemat 100%). Klik "Lanjutkan Stream" untuk melihat lagi.';
    } else if (hasRenderedFrame && deviceOnline) {
      stageOverlay.classList.add('hidden');
    }
  }

  // Extract exact avc1.PPCCLL codec string from H.264 Annex-B SPS NAL unit (type 7)
  function extractAvcCodecFromAnnexB(bytes) {
    for (let i = 0; i < bytes.length - 6; i++) {
      let startCodeLen = 0;
      if (bytes[i] === 0 && bytes[i + 1] === 0 && bytes[i + 2] === 1) {
        startCodeLen = 3;
      } else if (
        bytes[i] === 0 &&
        bytes[i + 1] === 0 &&
        bytes[i + 2] === 0 &&
        bytes[i + 3] === 1
      ) {
        startCodeLen = 4;
      }

      if (startCodeLen > 0) {
        const nalIdx = i + startCodeLen;
        const nalType = bytes[nalIdx] & 0x1f;
        if (nalType === 7 && nalIdx + 3 < bytes.length) {
          const profile = bytes[nalIdx + 1].toString(16).padStart(2, '0');
          const constraints = bytes[nalIdx + 2].toString(16).padStart(2, '0');
          const level = bytes[nalIdx + 3].toString(16).padStart(2, '0');
          return `avc1.${profile}${constraints}${level}`;
        }
        i = nalIdx;
      }
    }
    return 'avc1.42E01F';
  }

  function resetH264Decoder() {
    if (videoDecoder) {
      try {
        videoDecoder.close();
      } catch {
        // ignore
      }
      videoDecoder = null;
    }
    configuredCodecString = null;
    waitingForH264Keyframe = true;
    h264TimestampUs = 0;
  }

  function ensureH264Decoder(codecString) {
    if (!browserSupportsWebCodecs) return null;

    if (videoDecoder && videoDecoder.state === 'configured' && configuredCodecString === codecString) {
      return videoDecoder;
    }

    resetH264Decoder();

    videoDecoder = new VideoDecoder({
      output: (frame) => {
        try {
          const w = frame.displayWidth || frame.codedWidth;
          const h = frame.displayHeight || frame.codedHeight;
          if (w > 0 && h > 0 && (canvas.width !== w || canvas.height !== h)) {
            canvas.width = w;
            canvas.height = h;
          }
          ctx.drawImage(frame, 0, 0, canvas.width, canvas.height);
          framesThisSecond += 1;
          hasRenderedFrame = true;
          if (!isPaused) {
            stageOverlay.classList.add('hidden');
          }
        } finally {
          frame.close();
        }
      },
      error: () => {
        resetH264Decoder();
        if (ws && ws.readyState === WebSocket.OPEN) {
          ws.send(JSON.stringify({ type: 'request_keyframe' }));
        }
      }
    });

    videoDecoder.configure({
      codec: codecString,
      optimizeForLatency: true,
      hardwareAcceleration: 'prefer-hardware'
    });
    configuredCodecString = codecString;
    return videoDecoder;
  }

  function decodeH264Packet(frameType, payloadBytes) {
    if (!browserSupportsWebCodecs) return;

    const isKey = frameType === FRAME_TYPE_H264_KEY;
    if (isKey) {
      const codecString = extractAvcCodecFromAnnexB(payloadBytes);
      ensureH264Decoder(codecString);
      waitingForH264Keyframe = false;
    } else if (waitingForH264Keyframe || !videoDecoder || videoDecoder.state !== 'configured') {
      return;
    }

    // Keep latency low if decoder queue grows
    if (!isKey && videoDecoder.decodeQueueSize > 4) {
      return;
    }

    h264TimestampUs += 33_333;
    try {
      const chunk = new EncodedVideoChunk({
        type: isKey ? 'key' : 'delta',
        timestamp: h264TimestampUs,
        data: payloadBytes
      });
      videoDecoder.decode(chunk);
    } catch {
      resetH264Decoder();
      if (ws && ws.readyState === WebSocket.OPEN) {
        ws.send(JSON.stringify({ type: 'request_keyframe' }));
      }
    }
  }

  async function renderNextJpegBlob() {
    if (isRenderingJpeg || !pendingJpegBlob) return;
    isRenderingJpeg = true;
    const blob = pendingJpegBlob;
    pendingJpegBlob = null;

    try {
      if (window.createImageBitmap) {
        const bitmap = await createImageBitmap(blob);
        if (canvas.width !== bitmap.width || canvas.height !== bitmap.height) {
          canvas.width = bitmap.width;
          canvas.height = bitmap.height;
        }
        ctx.drawImage(bitmap, 0, 0);
        bitmap.close();
      } else {
        await new Promise((resolve, reject) => {
          const url = URL.createObjectURL(blob);
          const img = new Image();
          img.onload = () => {
            if (canvas.width !== img.width || canvas.height !== img.height) {
              canvas.width = img.width;
              canvas.height = img.height;
            }
            ctx.drawImage(img, 0, 0);
            URL.revokeObjectURL(url);
            resolve();
          };
          img.onerror = (err) => {
            URL.revokeObjectURL(url);
            reject(err);
          };
          img.src = url;
        });
      }

      framesThisSecond += 1;
      hasRenderedFrame = true;
      if (!isPaused) {
        stageOverlay.classList.add('hidden');
      }
    } catch {
      // Ignore single corrupt frame
    } finally {
      isRenderingJpeg = false;
      if (pendingJpegBlob) {
        requestAnimationFrame(renderNextJpegBlob);
      }
    }
  }

  function playPcmAudioChunk(pcmBytes) {
    if (!isAudioEnabled || pcmBytes.byteLength < 2) return;
    try {
      if (!audioCtx) {
        const AudioCtxClass = window.AudioContext || window.webkitAudioContext;
        if (!AudioCtxClass) return;
        audioCtx = new AudioCtxClass({ sampleRate: 16000 });
        nextAudioPlayTime = audioCtx.currentTime;
      }
      if (audioCtx.state === 'suspended') {
        audioCtx.resume();
      }

      const sampleCount = Math.floor(pcmBytes.byteLength / 2);
      const buffer = audioCtx.createBuffer(1, sampleCount, 16000);
      const channel = buffer.getChannelData(0);
      const view = new DataView(pcmBytes.buffer, pcmBytes.byteOffset, sampleCount * 2);
      for (let i = 0; i < sampleCount; i++) {
        channel[i] = view.getInt16(i * 2, true) / 32768;
      }

      const src = audioCtx.createBufferSource();
      src.buffer = buffer;
      src.connect(audioCtx.destination);

      const now = audioCtx.currentTime;
      if (nextAudioPlayTime < now || nextAudioPlayTime - now > 0.35) {
        nextAudioPlayTime = now + 0.04;
      }
      src.start(nextAudioPlayTime);
      nextAudioPlayTime += buffer.duration;
    } catch {
      // Ignore audio glitch
    }
  }

  async function deriveE2eeKey(deviceId, pin) {
    if (!browserSupportsE2ee) return null;
    const raw = new TextEncoder().encode(`kidwatch-e2ee-v1:${deviceId}:${pin}`);
    const hash = await window.crypto.subtle.digest('SHA-256', raw);
    return window.crypto.subtle.importKey('raw', hash, { name: 'AES-GCM' }, false, ['decrypt']);
  }

  async function handleBinaryFrame(arrayBuffer) {
    bytesThisSecond += arrayBuffer.byteLength;
    if (arrayBuffer.byteLength < 2) return;

    const bytes = new Uint8Array(arrayBuffer);
    const header = bytes[0];
    const isEncrypted = (header & 0x80) !== 0;
    const frameType = header & 0x7f;
    let payload = bytes.subarray(1);

    if (isEncrypted) {
      if (!e2eeCryptoKey || payload.byteLength < 29) return;
      try {
        const iv = payload.subarray(0, 12);
        const cipher = payload.subarray(12);
        const decrypted = await window.crypto.subtle.decrypt(
          { name: 'AES-GCM', iv },
          e2eeCryptoKey,
          cipher
        );
        payload = new Uint8Array(decrypted);
      } catch {
        return;
      }
    }

    if (frameType === FRAME_TYPE_H264_KEY || frameType === FRAME_TYPE_H264_DELTA) {
      decodeH264Packet(frameType, payload);
    } else if (frameType === FRAME_TYPE_JPEG) {
      pendingJpegBlob = new Blob([payload], { type: 'image/jpeg' });
      requestAnimationFrame(renderNextJpegBlob);
    } else if (frameType === FRAME_TYPE_AUDIO_PCM) {
      playPcmAudioChunk(payload);
    }
  }

  function connectSocket() {
    clearTimeout(reconnectTimer);
    clearInterval(pingInterval);
    resetH264Decoder();

    if (ws) {
      try {
        ws.onclose = null;
        ws.close();
      } catch {
        // ignore
      }
    }

    ws = new WebSocket(buildWsUrl());
    ws.binaryType = 'arraybuffer';

    ws.onopen = async () => {
      if (!credentials) return;
      e2eeCryptoKey = await deriveE2eeKey(credentials.deviceId, credentials.pin);
      ws.send(
        JSON.stringify({
          type: 'join_viewer',
          deviceId: credentials.deviceId,
          pin: credentials.pin,
          supportsH264: browserSupportsWebCodecs,
          supportsE2ee: Boolean(e2eeCryptoKey)
        })
      );

      pingInterval = setInterval(() => {
        if (ws && ws.readyState === WebSocket.OPEN) {
          ws.send(JSON.stringify({ type: 'ping', ts: Date.now() }));
        }
      }, 20_000);
    };

    ws.onmessage = (event) => {
      if (event.data instanceof ArrayBuffer) {
        handleBinaryFrame(event.data);
        return;
      }

      let msg;
      try {
        msg = JSON.parse(event.data);
      } catch {
        return;
      }

      switch (msg.type) {
        case 'join_error': {
          shouldReconnect = false;
          btnConnect.disabled = false;
          btnConnect.textContent = 'Mulai Pantau Layar';
          showLoginError(msg.message || 'Gagal menghubungkan ke perangkat.');
          if (!loginView.classList.contains('hidden')) {
            ws.close();
          } else {
            returnToLogin(msg.message);
          }
          break;
        }

        case 'joined': {
          btnConnect.disabled = false;
          btnConnect.textContent = 'Mulai Pantau Layar';
          showLoginError('');

          loginView.classList.add('hidden');
          viewerView.classList.remove('hidden');
          headerActions.classList.remove('hidden');

          lblDeviceCode.textContent = `#${msg.deviceId}`;
          deviceOnline = Boolean(msg.online);
          updateDeviceInfoUI(msg.deviceInfo);
          syncConfigUI(msg.streamConfig);

          const codecLabel = msg.streamConfig?.codec === 'h264' ? 'H.264' : 'JPEG';
          const e2eeLabel = msg.streamConfig?.e2ee ? ' • E2EE' : '';
          if (deviceOnline) {
            setBadge('live', `LIVE • ${codecLabel}${e2eeLabel}`);
            if (!hasRenderedFrame && !isPaused) {
              stageOverlay.classList.remove('hidden');
              overlayText.textContent = 'Memulai stream layar dari HP anak...';
            }
          } else {
            setBadge('waiting', 'Menunggu HP Anak');
            stageOverlay.classList.remove('hidden');
            overlayText.textContent =
              'HP anak sedang tidak terhubung ke internet. Otomatis tersambung saat sinyal HP anak kembali.';
          }
          break;
        }

        case 'device_status': {
          deviceOnline = Boolean(msg.online);
          updateDeviceInfoUI(msg.deviceInfo);
          if (deviceOnline) {
            setBadge('live', browserSupportsWebCodecs ? 'LIVE • H.264' : 'LIVE • JPEG');
            if (!isPaused && !hasRenderedFrame) {
              overlayText.textContent = 'Menerima gambar layar...';
            } else if (!isPaused && hasRenderedFrame) {
              stageOverlay.classList.add('hidden');
            }
          } else {
            resetH264Decoder();
            setBadge('waiting', 'Sinyal HP Anak Putus');
            stageOverlay.classList.remove('hidden');
            overlayText.textContent =
              'Koneksi internet HP anak terputus sementara. Menunggu koneksi ulang otomatis...';
          }
          break;
        }

        case 'stream_config_updated': {
          syncConfigUI(msg.streamConfig);
          break;
        }

        case 'child_ack': {
          lblCommandStatus.textContent = msg.message || 'Konfirmasi diterima dari HP anak.';
          if (msg.restLocked !== undefined) {
            isRestLocked = Boolean(msg.restLocked);
            btnRestLock.textContent = isRestLocked ? 'Buka Kunci Istirahat' : 'Kunci Mode Istirahat';
            btnRestLock.classList.toggle('active', isRestLocked);
          }
          break;
        }

        case 'command_error': {
          lblCommandStatus.textContent = msg.message || 'Perintah gagal dikirim.';
          break;
        }

        case 'force_disconnect': {
          shouldReconnect = false;
          returnToLogin(msg.message || 'Sesi berakhir. Silakan login kembali.');
          break;
        }

        default:
          break;
      }
    };

    ws.onclose = () => {
      clearInterval(pingInterval);
      if (!shouldReconnect) return;

      setBadge('offline', 'Menyambung ulang...');
      reconnectTimer = setTimeout(() => {
        if (shouldReconnect) connectSocket();
      }, 2500);
    };
  }

  function sendConfigUpdate(partial) {
    if (!ws || ws.readyState !== WebSocket.OPEN) return;
    ws.send(
      JSON.stringify({
        type: 'update_stream_config',
        ...partial
      })
    );
  }

  function returnToLogin(errorMessage = '') {
    shouldReconnect = false;
    clearTimeout(reconnectTimer);
    clearInterval(pingInterval);
    resetH264Decoder();
    if (ws) {
      try {
        ws.onclose = null;
        ws.close();
      } catch {
        // ignore
      }
      ws = null;
    }

    hasRenderedFrame = false;
    viewerView.classList.add('hidden');
    headerActions.classList.add('hidden');
    loginView.classList.remove('hidden');
    showLoginError(errorMessage);
  }

  // Form submit
  loginForm.addEventListener('submit', (e) => {
    e.preventDefault();
    const deviceId = inputDeviceId.value.trim().toUpperCase().replace(/[^A-Z0-9]/g, '');
    const pin = inputPin.value.trim();

    if (deviceId.length < 4) {
      showLoginError('Masukkan Kode Perangkat minimal 4 karakter.');
      return;
    }
    if (pin.length < 4) {
      showLoginError('Masukkan PIN minimal 4 karakter.');
      return;
    }

    if (chkRemember.checked) {
      localStorage.setItem('kidwatch_device_id', deviceId);
    } else {
      localStorage.removeItem('kidwatch_device_id');
    }

    credentials = { deviceId, pin };
    shouldReconnect = true;
    hasRenderedFrame = false;
    btnConnect.disabled = true;
    btnConnect.textContent = 'Menghubungkan...';
    showLoginError('');

    connectSocket();
  });

  btnDisconnect.addEventListener('click', () => {
    inputPin.value = '';
    returnToLogin('');
  });

  // Quality presets
  presetButtons.forEach((btn) => {
    btn.addEventListener('click', () => {
      const preset = PRESETS[btn.dataset.preset];
      if (!preset) return;
      sendConfigUpdate({
        maxWidth: preset.maxWidth,
        quality: preset.quality,
        fps: preset.fps,
        bitrateKbps: preset.bitrateKbps,
        paused: false
      });
    });
  });

  rangeFps.addEventListener('input', () => {
    lblFpsTarget.textContent = `${rangeFps.value} FPS`;
  });

  rangeFps.addEventListener('change', () => {
    sendConfigUpdate({ fps: Number(rangeFps.value) });
  });

  btnAudio.addEventListener('click', () => {
    const nextAudio = !isAudioEnabled;
    if (nextAudio && !audioCtx) {
      const AudioCtxClass = window.AudioContext || window.webkitAudioContext;
      if (AudioCtxClass) {
        audioCtx = new AudioCtxClass({ sampleRate: 16000 });
        nextAudioPlayTime = audioCtx.currentTime;
      }
    }
    sendConfigUpdate({ audioEnabled: nextAudio });
  });

  btnPause.addEventListener('click', () => {
    sendConfigUpdate({ paused: !isPaused });
  });

  btnSendNotice.addEventListener('click', () => {
    if (!ws || ws.readyState !== WebSocket.OPEN) return;
    const text = inputNoticeMsg.value.trim() || 'Orang tua memanggilmu!';
    ws.send(JSON.stringify({ type: 'parent_command', command: 'notify', message: text }));
    lblCommandStatus.textContent = `Pesan dikirim: "${text}"`;
    inputNoticeMsg.value = '';
  });

  btnRestLock.addEventListener('click', () => {
    if (!ws || ws.readyState !== WebSocket.OPEN) return;
    const nextLock = !isRestLocked;
    ws.send(
      JSON.stringify({
        type: 'parent_command',
        command: 'lock_rest',
        enabled: nextLock,
        message: 'Waktunya istirahat / belajar dulu ya!',
        durationMin: 0
      })
    );
    lblCommandStatus.textContent = nextLock
      ? 'Mengaktifkan Mode Istirahat di HP anak...'
      : 'Membuka Kunci Mode Istirahat di HP anak...';
  });

  btnScreenshot.addEventListener('click', () => {
    if (!hasRenderedFrame) return;
    const link = document.createElement('a');
    const stamp = new Date().toISOString().replace(/[:.]/g, '-');
    link.download = `KidWatch-${credentials?.deviceId || 'screen'}-${stamp}.png`;
    link.href = canvas.toDataURL('image/png');
    link.click();
  });

  btnFullscreen.addEventListener('click', () => {
    if (!document.fullscreenElement) {
      stageContainer.requestFullscreen?.();
    } else {
      document.exitFullscreen?.();
    }
  });

  // Click on canvas sends remote guidance pointer to target device
  canvas.addEventListener('click', (e) => {
    if (!ws || ws.readyState !== WebSocket.OPEN || !hasRenderedFrame) return;
    const rect = canvas.getBoundingClientRect();
    if (rect.width <= 0 || rect.height <= 0) return;
    const x = (e.clientX - rect.left) / rect.width;
    const y = (e.clientY - rect.top) / rect.height;
    ws.send(JSON.stringify({ type: 'parent_command', command: 'pointer', x, y }));
    lblCommandStatus.textContent = 'Pointer bantuan ditampilkan di layar perangkat.';
  });

  // 1-second FPS & bandwidth meter
  setInterval(() => {
    statFps.textContent = `${framesThisSecond} FPS`;
    const kbps = (bytesThisSecond / 1024).toFixed(1);
    statBitrate.textContent = `${kbps} KB/s`;
    framesThisSecond = 0;
    bytesThisSecond = 0;
  }, 1000);
})();
