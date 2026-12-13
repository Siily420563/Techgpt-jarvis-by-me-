/* ==========================================================================
   JARVIS MODULAR LIQUID GLASS & 3D PARTICLE BUBBLE ORB CONTROLLER
   Standalone file: Remove the <link> & <script> tags in index.html to revert
   ========================================================================== */
(function () {
  'use strict';

  // ---- 1. Automatic & Manual Light / Dark Theme Synchronization ----
  let currentTheme = 'light';
  let currentThemeMode = 'system';
  let themeToggleBtn = null;

  function renderThemeToggleIcon() {
    if (!themeToggleBtn) return;
    const isDark = currentTheme === 'dark';
    themeToggleBtn.setAttribute('aria-label', isDark ? 'Switch to Light Mode' : 'Switch to Dark Mode');
    themeToggleBtn.setAttribute('title', isDark ? 'Switch to Light Mode' : 'Switch to Dark Mode');
    if (isDark) {
      // Sun icon when in Dark mode (tap to switch to Light)
      themeToggleBtn.innerHTML =
        '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">' +
        '<circle cx="12" cy="12" r="4.5"></circle>' +
        '<line x1="12" y1="2" x2="12" y2="4.5"></line>' +
        '<line x1="12" y1="19.5" x2="12" y2="22"></line>' +
        '<line x1="4.93" y1="4.93" x2="6.7" y2="6.7"></line>' +
        '<line x1="17.3" y1="17.3" x2="19.07" y2="19.07"></line>' +
        '<line x1="2" y1="12" x2="4.5" y2="12"></line>' +
        '<line x1="19.5" y1="12" x2="22" y2="12"></line>' +
        '<line x1="4.93" y1="19.07" x2="6.7" y2="17.3"></line>' +
        '<line x1="17.3" y1="6.7" x2="19.07" y2="4.93"></line>' +
        '</svg>';
    } else {
      // Moon icon when in Light mode (tap to switch to Dark)
      themeToggleBtn.innerHTML =
        '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">' +
        '<path d="M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z"></path>' +
        '</svg>';
    }
  }

  function applyTheme(mode, prefMode) {
    if (prefMode) {
      currentThemeMode = prefMode;
      document.documentElement.setAttribute('data-theme-mode', prefMode);
    }
    currentTheme = mode === 'dark' ? 'dark' : 'light';
    document.documentElement.setAttribute('data-theme', currentTheme);
    if (currentTheme === 'dark') {
      document.documentElement.classList.add('dark');
    } else {
      document.documentElement.classList.remove('dark');
    }
    renderThemeToggleIcon();
  }

  // Native bridge hook so Android Activity can push system or manual theme changes
  window.setSystemColorScheme = function (mode, prefMode) {
    applyTheme(mode, prefMode);
  };

  // Browser / WebView media query auto-detection (used when in system/auto mode)
  const mq = window.matchMedia ? window.matchMedia('(prefers-color-scheme: dark)') : null;
  if (mq) {
    applyTheme(mq.matches ? 'dark' : 'light');
    const onMqChange = (e) => {
      if (currentThemeMode === 'system') {
        applyTheme(e.matches ? 'dark' : 'light', 'system');
      }
    };
    if (typeof mq.addEventListener === 'function') {
      mq.addEventListener('change', onMqChange);
    } else if (typeof mq.addListener === 'function') {
      mq.addListener(onMqChange);
    }
  } else {
    applyTheme('light');
  }

  // ---- 2. Clean Header Icons & Manual Light/Dark Theme Toggle Button ----
  const coreMarkIcon = document.getElementById('core-mark-icon');
  if (coreMarkIcon) {
    coreMarkIcon.setAttribute('viewBox', '0 0 24 24');
    coreMarkIcon.innerHTML =
      '<path fill="currentColor" d="M20 2H4c-1.1 0-2 .9-2 2v18l4-4h14c1.1 0 2-.9 2-2V4c0-1.1-.9-2-2-2zM8 11c-.55 0-1-.45-1-1s.45-1 1-1 1 .45 1 1-.45 1-1 1zm4 0c-.55 0-1-.45-1-1s.45-1 1-1 1 .45 1 1-.45 1-1 1zm4 0c-.55 0-1-.45-1-1s.45-1 1-1 1 .45 1 1-.45 1-1 1z"/>';
  }

  const settingsBtn = document.getElementById('settings-trigger-btn');
  if (settingsBtn) {
    const svg = settingsBtn.querySelector('svg');
    if (svg) {
      svg.setAttribute('fill', 'currentColor');
      svg.setAttribute('stroke', 'none');
      svg.innerHTML =
        '<path d="M19.14 12.94c.04-.3.06-.61.06-.94 0-.32-.02-.64-.07-.94l2.03-1.58a.49.49 0 0 0 .12-.61l-1.92-3.32a.488.488 0 0 0-.59-.22l-2.39.96c-.5-.38-1.03-.7-1.62-.94l-.36-2.54a.484.484 0 0 0-.48-.41h-3.84c-.24 0-.43.17-.47.41l-.36 2.54c-.59.24-1.13.57-1.62.94l-2.39-.96c-.22-.08-.47 0-.59.22L2.74 8.87c-.12.21-.08.47.12.61l2.03 1.58c-.05.3-.09.63-.09.94s.02.64.07.94l-2.03 1.58a.49.49 0 0 0-.12.61l1.92 3.32c.12.22.37.29.59.22l2.39-.96c.5.38 1.03.7 1.62.94l.36 2.54c.05.24.24.41.48.41h3.84c.24 0 .44-.17.47-.41l.36-2.54c.59-.24 1.13-.56 1.62-.94l2.39.96c.22.08.47 0 .59-.22l1.92-3.32c.12-.22.07-.47-.12-.61l-2.01-1.58zM12 15.6c-1.98 0-3.6-1.62-3.6-3.6s1.62-3.6 3.6-3.6 3.6 1.62 3.6 3.6-1.62 3.6-3.6 3.6z"/>';
    }

    // Insert manual Light/Dark Theme Toggle button right next to Settings button
    if (settingsBtn.parentNode && !document.getElementById('theme-toggle-btn')) {
      themeToggleBtn = document.createElement('button');
      themeToggleBtn.id = 'theme-toggle-btn';
      themeToggleBtn.type = 'button';
      themeToggleBtn.className = 'lg-theme-toggle-btn';
      renderThemeToggleIcon();
      themeToggleBtn.addEventListener('click', () => {
        const nextTheme = currentTheme === 'dark' ? 'light' : 'dark';
        applyTheme(nextTheme, nextTheme);
        if (window.JarvisBridge && typeof window.JarvisBridge.onThemeToggleClicked === 'function') {
          window.JarvisBridge.onThemeToggleClicked();
        }
      });
      settingsBtn.parentNode.insertBefore(themeToggleBtn, settingsBtn);
    }
  }

  // ---- 3. Status Pill Below Orb (Reflects Existing Power & State) ----
  const arcReactor = document.getElementById('arc-reactor');
  const powerBtn = document.getElementById('power-toggle-btn');
  const powerText = document.getElementById('power-status-text');
  let pillEl = null;
  let pillLabelEl = null;
  let pillSubEl = null;

  if (arcReactor && arcReactor.parentNode) {
    const wrap = document.createElement('div');
    wrap.className = 'lg-orb-status-pill-wrap';
    wrap.innerHTML =
      '<button type="button" class="lg-orb-status-pill" id="lg-status-pill" data-online="false">' +
      '  <span class="lg-orb-status-dot"></span>' +
      '  <span id="lg-status-pill-label">JARVIS OFF · TAP TO START</span>' +
      '</button>' +
      '<span class="lg-orb-status-sub" id="lg-status-pill-sub">Tap mic or orb to power on</span>';
    arcReactor.parentNode.insertBefore(wrap, arcReactor.nextSibling);

    pillEl = document.getElementById('lg-status-pill');
    pillLabelEl = document.getElementById('lg-status-pill-label');
    pillSubEl = document.getElementById('lg-status-pill-sub');

    if (pillEl && powerBtn) {
      pillEl.addEventListener('click', () => {
        powerBtn.click();
      });
    }
  }

  let isPowerOn = false;
  let currentOrbState = 'idle';
  let currentPersonaDisplay = 'F.R.I.D.A.Y.';

  function refreshStatusPill() {
    if (!pillEl || !pillLabelEl || !pillSubEl) return;
    const upperName = (currentPersonaDisplay || 'F.R.I.D.A.Y.').toUpperCase();
    pillEl.setAttribute('data-online', isPowerOn ? 'true' : 'false');
    if (!isPowerOn) {
      pillLabelEl.textContent = upperName + ' OFF · TAP TO START';
      pillSubEl.textContent = 'Tap mic or orb to power on';
    } else {
      if (currentOrbState === 'listening') {
        pillLabelEl.textContent = upperName + ' ONLINE · LISTENING';
        pillSubEl.textContent = 'Speak naturally — ' + currentPersonaDisplay + ' is listening';
      } else if (currentOrbState === 'thinking') {
        pillLabelEl.textContent = upperName + ' ONLINE · PROCESSING';
        pillSubEl.textContent = 'Analyzing your request…';
      } else if (currentOrbState === 'speaking') {
        pillLabelEl.textContent = upperName + ' ONLINE · SPEAKING';
        pillSubEl.textContent = 'Tap orb or mic to interrupt';
      } else {
        pillLabelEl.textContent = upperName + ' ONLINE · ACTIVE';
        pillSubEl.textContent = 'Tap pill to sleep or speak anytime';
      }
    }
  }

  window.setHudPersonaLabel = function (displayName) {
    currentPersonaDisplay = (displayName && String(displayName).trim()) ? String(displayName).trim() : 'F.R.I.D.A.Y.';
    refreshStatusPill();
  };

  // Wrap existing global hooks non-destructively so native calls update both HUD and Particle Orb
  let liveEnergy = 0;
  let liveBass = 0;
  let liveMid = 0;
  let liveHigh = 0;

  const origSetPowerState = window.setPowerState;
  window.setPowerState = function (isOn) {
    isPowerOn = !!isOn;
    if (typeof origSetPowerState === 'function') {
      origSetPowerState(isOn);
    }
    refreshStatusPill();
  };

  const origSetOrbState = window.setOrbState;
  window.setOrbState = function (stateName, level) {
    currentOrbState = (stateName || 'idle').toLowerCase();
    if (typeof level === 'number') {
      liveEnergy = Math.max(0, Math.min(1, level));
    }
    if (typeof origSetOrbState === 'function') {
      origSetOrbState(stateName, level);
    }
    refreshStatusPill();
  };

  const origSetAudioLevel = window.setAudioLevel;
  window.setAudioLevel = function (level) {
    liveEnergy = Math.max(0, Math.min(1, level || 0));
    if (typeof origSetAudioLevel === 'function') {
      origSetAudioLevel(level);
    }
  };

  const origSetAudioFrequency = window.setAudioFrequency;
  window.setAudioFrequency = function (amp, pitchHz, bass, mid, high) {
    liveEnergy = Math.max(0, Math.min(1, amp || 0));
    liveBass = Math.max(0, Math.min(1, bass || 0));
    liveMid = Math.max(0, Math.min(1, mid || 0));
    liveHigh = Math.max(0, Math.min(1, high || 0));
    if (typeof origSetAudioFrequency === 'function') {
      origSetAudioFrequency(amp, pitchHz, bass, mid, high);
    }
  };

  // Check initial power text state
  if (powerText) {
    isPowerOn = powerText.textContent.trim().toLowerCase() === 'online';
    refreshStatusPill();
  }

  // ---- 4. 3D Dotted Particle Bubble Sphere Renderer ----
  const orbCore = document.getElementById('orb-core');
  if (!orbCore) return;

  const pCanvas = document.createElement('canvas');
  pCanvas.className = 'lg-particle-orb-canvas';
  orbCore.appendChild(pCanvas);
  const ctx = pCanvas.getContext('2d');

  const NUM_PARTICLES = 920;
  const particles = [];
  const goldenRatio = (1 + Math.sqrt(5)) / 2;

  for (let i = 0; i < NUM_PARTICLES; i++) {
    const theta = (2 * Math.PI * i) / goldenRatio;
    const phi = Math.acos(1 - (2 * (i + 0.5)) / NUM_PARTICLES);
    const x = Math.cos(theta) * Math.sin(phi);
    const y = Math.sin(theta) * Math.sin(phi);
    const z = Math.cos(phi);
    particles.push({
      bx: x,
      by: y,
      bz: z,
      seed: (i * 1.37) % (Math.PI * 2),
      size: 1.15 + (i % 4) * 0.32
    });
  }

  function resizeParticleCanvas() {
    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    const rect = orbCore.getBoundingClientRect();
    const w = Math.max(200, rect.width || 244);
    const h = Math.max(200, rect.height || 244);
    if (pCanvas.width !== Math.round(w * dpr) || pCanvas.height !== Math.round(h * dpr)) {
      pCanvas.width = Math.round(w * dpr);
      pCanvas.height = Math.round(h * dpr);
    }
  }
  resizeParticleCanvas();
  window.addEventListener('resize', resizeParticleCanvas);

  let rotY = 0;
  let rotX = 0.25;
  let smoothEnergy = 0;

  function renderParticleSphere(ts) {
    if (!ctx) return;
    resizeParticleCanvas();

    const w = pCanvas.width;
    const h = pCanvas.height;
    const cx = w * 0.5;
    const cy = h * 0.5;
    const baseRadius = Math.min(w, h) * 0.375;

    ctx.clearRect(0, 0, w, h);

    // Smooth energy decay
    const targetEnergy =
      currentOrbState === 'listening' || currentOrbState === 'speaking'
        ? Math.max(0.12, liveEnergy)
        : currentOrbState === 'thinking'
        ? 0.28 + 0.15 * Math.sin(ts * 0.006)
        : 0.03;
    smoothEnergy += (targetEnergy - smoothEnergy) * 0.14;
    liveEnergy *= 0.92;

    const speedMultiplier =
      currentOrbState === 'thinking'
        ? 2.2
        : currentOrbState === 'speaking' || currentOrbState === 'listening'
        ? 1.4 + smoothEnergy * 1.8
        : 0.55;

    rotY += 0.0045 * speedMultiplier;
    rotX = 0.22 * Math.sin(ts * 0.0005);

    const cosY = Math.cos(rotY);
    const sinY = Math.sin(rotY);
    const cosX = Math.cos(rotX);
    const sinX = Math.sin(rotX);

    const isDark = currentTheme === 'dark';

    // Soft inner core glow
    const innerGrad = ctx.createRadialGradient(cx, cy, baseRadius * 0.05, cx, cy, baseRadius * 1.15);
    if (isDark) {
      innerGrad.addColorStop(0, 'rgba(56, 189, 248, 0.14)');
      innerGrad.addColorStop(0.55, 'rgba(168, 85, 247, 0.12)');
      innerGrad.addColorStop(1, 'rgba(15, 23, 42, 0.0)');
    } else {
      innerGrad.addColorStop(0, 'rgba(244, 114, 182, 0.16)');
      innerGrad.addColorStop(0.6, 'rgba(192, 132, 252, 0.14)');
      innerGrad.addColorStop(1, 'rgba(255, 255, 255, 0.0)');
    }
    ctx.fillStyle = innerGrad;
    ctx.beginPath();
    ctx.arc(cx, cy, baseRadius * 1.15, 0, Math.PI * 2);
    ctx.fill();

    // Project and sort 3D particles
    const t = ts * 0.0022;
    const dpr = Math.min(window.devicePixelRatio || 1, 2);

    for (let i = 0; i < NUM_PARTICLES; i++) {
      const p = particles[i];

      // Organic surface ripple when speaking/listening
      const wave =
        Math.sin(p.bx * 4.5 + t * 2.0 + p.seed) *
        Math.cos(p.by * 4.5 - t * 1.7) *
        (0.025 + smoothEnergy * 0.16 + liveBass * 0.08);
      const rScale = 1 + wave;

      const px = p.bx * rScale;
      const py = p.by * rScale;
      const pz = p.bz * rScale;

      // Rotate Y then X
      const x1 = px * cosY - pz * sinY;
      const z1 = pz * cosY + px * sinY;
      const y1 = py * cosX - z1 * sinX;
      const z2 = z1 * cosX + py * sinX;

      // Perspective projection
      const depth = 2.6 / (2.6 - z2 * 0.75);
      const sx = cx + x1 * baseRadius * depth * 0.86;
      const sy = cy + y1 * baseRadius * depth * 0.86;

      // Alpha & size based on Z depth (front hemisphere brighter, back hemisphere softer)
      const normZ = (z2 + 1) * 0.5; // 0 (back) -> 1 (front)
      const alpha = Math.max(0.14, Math.min(0.95, 0.18 + normZ * 0.76));
      const dotRadius = p.size * dpr * (0.65 + normZ * 0.55) * (1 + smoothEnergy * 0.25);

      if (isDark) {
        // Dark mode: Cyan -> Electric Blue -> Violet gradient across sphere
        const r = Math.round(56 + (1 - normZ) * 112 + (p.by + 1) * 35);
        const g = Math.round(140 + normZ * 65 - (p.bx + 1) * 25);
        const b = 248;
        ctx.fillStyle = `rgba(${r},${g},${b},${alpha.toFixed(2)})`;
      } else {
        // Light mode (Screenshot match): Rose-Crimson -> Berry -> Soft Violet dots
        const r = Math.round(195 + normZ * 35);
        const g = Math.round(48 + (1 - normZ) * 55 + (p.by + 1) * 18);
        const b = Math.round(108 + (p.bx + 1) * 48);
        ctx.fillStyle = `rgba(${r},${g},${b},${alpha.toFixed(2)})`;
      }

      ctx.beginPath();
      ctx.arc(sx, sy, dotRadius, 0, Math.PI * 2);
      ctx.fill();
    }

    requestAnimationFrame(renderParticleSphere);
  }

  requestAnimationFrame(renderParticleSphere);
})();
