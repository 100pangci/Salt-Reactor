'use strict';
/* ============================================================
 *  Salt Reactor 桥接层
 * ------------------------------------------------------------
 *  原版 reactor-webgl 的 app.js 完全保留：几何、相机、Bloom、
 *  顶点缓冲与动画循环都不改动。本文件只在运行时替换它的
 *  “音频数据来源”：
 *
 *  1. 屏蔽麦克风 / 导入文件，只保留「演示信号」与宿主频谱；
 *  2. 用 getByteFrequencyData / getFloatTimeDomainData 的替身
 *     接收宿主通过 WebView2 共享内存或消息传来的 1024 个
 *     频谱 Bin 与 2048 个波形样本；
 *  3. 把灵敏度、平滑度、Bloom、FPS、置顶、全屏等设置写回
 *     app.js 中已存在的同名状态（gain / smoothing / ...），
 *     不建立第二套配置。
 * ============================================================ */
(function () {
  const HOST_SOURCE = 'host';
  const CHANNEL = window.chrome && window.chrome.webview;

  const state = {
    ready: false,
    active: false,
    bins: new Uint8Array(1024),
    wave: new Float32Array(2048),
    energy: 0,
    sampleRate: 44100,
    settings: {
      gain: 1.4,
      smoothing: 0.75,
      bloom: true,
      fps: 60,
      alwaysOnTop: false,
      fullscreen: false,
      audioSource: 'process'
    },
    receivedAt: 0,
    frames: 0,
    fpsFrames: 0,
    fpsLast: performance.now(),
    hostFps: 0
  };

  function postJson(value) {
    if (!CHANNEL) return;
    try { CHANNEL.postMessage(value); } catch (e) { /* host may be closing */ }
  }

  function log(message) {
    postJson({ type: 'log', message: String(message) });
  }

  function decodeBase64(text) {
    const binary = atob(text);
    const out = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i++) out[i] = binary.charCodeAt(i);
    return out;
  }

  /* ---------- 宿主消息 ---------- */
  if (CHANNEL) {
    CHANNEL.addEventListener('message', function (event) {
      const message = event.data;
      if (!message || typeof message !== 'object') return;
      switch (message.type) {
        case 'audio':
          if (typeof message.bins === 'string') {
            const decoded = decodeBase64(message.bins);
            if (decoded.length === state.bins.length) state.bins.set(decoded);
          }
          state.energy = typeof message.energy === 'number' ? message.energy : 0;
          if (typeof message.sampleRate === 'number' && message.sampleRate > 0) {
            state.sampleRate = message.sampleRate;
          }
          state.active = message.active === true;
          state.receivedAt = performance.now();
          state.frames++;
          break;
        case 'settings':
          applySettings(message);
          break;
        case 'visibility':
          state.hidden = message.visible === false;
          break;
        case 'host-fullscreen':
          // 宿主已切换窗口全屏（由 F11 / Esc / 网页全屏按钮触发）
          state.settings.fullscreen = message.value === true;
          syncFullscreenUi();
          break;
      }
    });
  }

  function applySettings(next) {
    const s = state.settings;
    if (typeof next.gain === 'number') s.gain = Math.max(0.1, Math.min(8, next.gain));
    if (typeof next.smoothing === 'number') s.smoothing = Math.max(0, Math.min(0.95, next.smoothing));
    if (typeof next.bloom === 'boolean') s.bloom = next.bloom;
    if (typeof next.fps === 'number') s.fps = next.fps;
    if (typeof next.alwaysOnTop === 'boolean') s.alwaysOnTop = next.alwaysOnTop;
    if (typeof next.fullscreen === 'boolean') s.fullscreen = next.fullscreen;
    if (typeof next.audioSource === 'string') s.audioSource = next.audioSource;
    // 写入 app.js 的现有状态，让动画与后处理直接采用同一份设置
    if (typeof window.applyHostSettings === 'function') {
      window.applyHostSettings(s);
    }
  }

  /* ---------- 注入 app.js 的适配点 ---------- */
  // app.js 在顶层执行，window.__reactorHost 必须在此之前就绪，
  // 因此 bridge.js 在 index.html 中先于 app.js 加载。
  const analyserProxy = {
    fftSize: 2048,
    frequencyBinCount: 1024,
    minDecibels: -100,
    maxDecibels: -30,
    smoothingTimeConstant: 0.75,
    getByteFrequencyData: function (target) {
      const fresh = performance.now() - state.receivedAt < 400;
      if (!state.active || !fresh) {
        // 播放暂停 / 未捕获：返回全零，让控制棒按原始平滑参数自然回落
        target.fill(0);
        return;
      }
      target.set(state.bins.subarray(0, Math.min(target.length, state.bins.length)));
    },
    getFloatTimeDomainData: function (target) {
      const fresh = performance.now() - state.receivedAt < 400;
      if (!state.active || !fresh) { target.fill(0); return; }
      target.set(state.wave.subarray(0, Math.min(target.length, state.wave.length)));
    },
    getByteTimeDomainData: function (target) {
      const fresh = performance.now() - state.receivedAt < 400;
      if (!state.active || !fresh) { target.fill(128); return; }
      const n = Math.min(target.length, state.wave.length);
      for (let i = 0; i < n; i++) {
        target[i] = Math.max(0, Math.min(255, Math.round(state.wave[i] * 128 + 128)));
      }
    },
    connect: function () {},
    disconnect: function () {}
  };

  window.__reactorHost = {
    source: HOST_SOURCE,
    analyser: analyserProxy,
    state: state,
    post: postJson,
    ready: function () { state.ready = true; postJson({ type: 'bridge-ready' }); },
    selectHostSource: function () { state.active = true; }
  };

  /* ---------- 重写原版界面中的音源切换 ---------- */
  // 在原版中「演示信号 / 麦克风 / 导入文件」属于页面自己的交互；
  // 反应堆由 Salt Player 播放驱动，因此这里固定为「Salt Player」。
  function patchInterface() {
    const demo = document.getElementById('demo');
    const mic = document.getElementById('mic');
    const upload = document.getElementById('upload');
    const file = document.getElementById('file');
    const play = document.getElementById('play');
    const status = document.getElementById('status');
    const trackname = document.getElementById('trackname');
    const tracksub = document.getElementById('tracksub');
    const duration = document.getElementById('duration');
    const elapsed = document.getElementById('elapsed');

    if (demo) {
      demo.textContent = 'Salt Player';
      demo.classList.add('selected');
      demo.onclick = function () { postJson({ type: 'focus-host' }); };
    }
    if (mic) {
      mic.textContent = '随播放自动驱动';
      mic.classList.remove('selected');
      mic.onclick = function () { postJson({ type: 'focus-host' }); };
    }
    if (upload) upload.style.display = 'none';
    if (file) file.style.display = 'none';
    if (play) {
      play.style.display = 'none';
    }
    if (duration) duration.textContent = 'SALT PLAYER / LIVE';
    if (elapsed) elapsed.textContent = '00:00';
    if (trackname) trackname.textContent = 'SALT PLAYER / 实时音频';
    if (tracksub) tracksub.textContent = '控制棒随 Salt Player 的真实频谱运动';

    const hint = document.getElementById('message');
    if (hint) {
      hint.textContent = '音频仅在本机由 Salt Player 捕获与分析，不上传、不录制、不落盘。' +
        '灵敏度与平滑度请在 Salt Player 的插件配置页调整。';
    }

    // 配置以插件配置页为唯一来源：窗口内滑块只显示当前值，不提供第二套输入
    for (const id of ['gain', 'smooth']) {
      const slider = document.getElementById(id);
      if (slider) { slider.disabled = true; slider.style.opacity = '0.5'; }
    }

    // 频谱小图使用宿主的 bins，不需要原版的 seek 拖拽
    const seek = document.getElementById('seek');
    if (seek) { seek.disabled = true; seek.style.opacity = '0.35'; }

    // 顶部文案
    const note = document.querySelector('.top-note');
    if (note) note.textContent = 'Salt Player 正在播放的声音，进入堆芯。';
    const subtitle = document.querySelector('.live span');
    if (subtitle) subtitle.id = 'status';
    if (status) status.textContent = '待机 · 等待 Salt Player 音频';
  }

  function syncFullscreenUi() {
    const button = document.getElementById('fullscreen');
    if (button) button.textContent = state.settings.fullscreen ? '退出全屏 ↙' : '全屏 ↗';
  }

  // 原版 app.js 中的全屏按钮与 F11/Esc 都通过浏览器 Fullscreen API，
  // 这里改为请求宿主切换窗口全屏，避免 WebView2 内嵌全屏与窗口状态冲突。
  function patchFullscreen() {
    const button = document.getElementById('fullscreen');
    if (button) {
      button.onclick = function () {
        postJson({ type: 'fullscreen', value: !state.settings.fullscreen });
      };
    }
    document.addEventListener('keydown', function (e) {
      if (e.repeat) return;
      if (e.key === 'F11') {
        e.preventDefault();
        e.stopPropagation();
        postJson({ type: 'fullscreen', value: !state.settings.fullscreen });
      } else if (e.key === 'Escape' && state.settings.fullscreen) {
        e.preventDefault();
        e.stopPropagation();
        postJson({ type: 'fullscreen', value: false });
      }
    }, true);
  }

  /* ---------- 宿主状态显示 ---------- */
  function tickUi() {
    const now = performance.now();
    try {
      const status = document.getElementById('status');
      if (status) {
        const fresh = now - state.receivedAt < 400;
        if (!state.ready) status.textContent = '正在连接 Salt Player…';
        else if (state.active && fresh) status.textContent = '运行中 · Salt Player 实时频谱';
        else if (state.settings.audioSource === 'system') status.textContent = '待机 · 系统输出捕获';
        else status.textContent = '待机 · 等待 Salt Player 音频';
      }
      // 帧率显示归 app.js 所有（它统计的是真实渲染帧数，已含 FPS 上限）；
      // 这里只读取用于宿主状态回报，不写 DOM。
      const fpsElement = document.getElementById('fps');
      if (fpsElement) {
        const value = parseInt(fpsElement.textContent, 10);
        if (value > 0) state.hostFps = value;
      }
      // 每 5 秒向宿主回报一次页面侧状态，写入辅助日志便于自检
      if (now - (state.lastStatsAt || 0) >= 5000) {
        state.lastStatsAt = now;
        postJson({
          type: 'stats',
          frames: state.frames,
          active: state.active,
          energy: Math.round(state.energy * 10000) / 10000,
          fps: state.hostFps
        });
      }
    } catch (error) {
      postJson({ type: 'log', message: 'tickUi: ' + (error && error.message) });
    }

    if (!state.hidden) requestAnimationFrame(tickUi);
    else {
      // 最小化时暂停界面刷新，恢复可见后继续
      window.addEventListener('focus', function () { requestAnimationFrame(tickUi); }, { once: true });
    }
  }

  /* ---------- 错误提示 ---------- */
  function reportFatal(message) {
    postJson({ type: 'log', message: message });
    const hint = document.getElementById('message');
    if (hint) {
      hint.textContent = message;
      hint.style.color = '#ff5a76';
    }
  }

  window.__reactorBridge = {
    fail: reportFatal,
    patchInterface: patchInterface,
    patchFullscreen: patchFullscreen,
    syncFullscreenUi: syncFullscreenUi,
    state: state
  };

  /* ---------- 启动 ---------- */
  if (!CHANNEL) {
    reportFatal('未检测到 Salt Reactor 宿主桥，请通过 Salt Player 打开反应堆窗口。');
    return;
  }
  if (!window.WebGL2RenderingContext) {
    reportFatal('当前 WebView2 环境不支持 WebGL2。');
    postJson({ type: 'webgl-missing' });
    return;
  }

  // 等待 app.js 完成初始化后再替换界面与启动宿主状态刷新
  window.addEventListener('load', function () {
    patchInterface();
    patchFullscreen();
    syncFullscreenUi();
    requestAnimationFrame(tickUi);
    window.__reactorHost.ready();
  });
})();
