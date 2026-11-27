// 만화 번역 오버레이 — 페이지 안에서 이미지 찾기 + 번역 덧씌우기
(() => {
  if (window.__mtoLoaded) return;
  window.__mtoLoaded = true;

  const records = new Map(); // img -> { src, state, wrap, items, fit }
  let settings = null;
  let auto = false;
  let visible = true;
  let queue = [];
  let running = 0;
  let io = null;
  let loopOn = false;
  let captureChain = Promise.resolve();

  /* ---------------- 기본 요소 ---------------- */

  const root = document.createElement('div');
  root.id = 'mto-root';
  document.documentElement.appendChild(root);

  const toast = document.createElement('div');
  toast.id = 'mto-toast';
  document.documentElement.appendChild(toast);
  let toastTimer = null;

  function showToast(text, sticky = false) {
    toast.textContent = text;
    toast.classList.add('mto-show');
    clearTimeout(toastTimer);
    if (!sticky) toastTimer = setTimeout(() => toast.classList.remove('mto-show'), 2500);
  }
  function updateProgress() {
    let done = 0, fail = 0;
    for (const r of records.values()) { if (r.state === 'done') done++; if (r.state === 'error') fail++; }
    const busy = running + queue.length;
    if (busy) showToast(`번역 중… ${busy}장 남음 · 완료 ${done}장${fail ? ` · 실패 ${fail}장` : ''}`, true);
    else showToast(`번역 완료 ${done}장${fail ? ` · 실패 ${fail}장 (빨간 표시를 눌러 다시 시도)` : ''}${auto ? ' · 자동 번역 켜짐' : ''}`);
  }

  const send = msg => chrome.runtime.sendMessage(msg);
  const sleep = ms => new Promise(r => setTimeout(r, ms));
  const srcOf = img => img.currentSrc || img.src || '';

  async function loadSettings() {
    settings = await send({ type: 'getSettings' });
  }

  /* ---------------- 이미지 고르기 ---------------- */

  function isCandidate(img, force = false) {
    if (!img.complete || !img.naturalWidth) return false;
    if (img.closest('#mto-root')) return false;
    if (force) return true;
    const min = settings?.minSize ?? 250;
    if (img.naturalWidth < min || img.naturalHeight < min) return false;
    const r = img.getBoundingClientRect();
    return r.width >= 150 && r.height >= 150;
  }

  function nearViewport(img) {
    const r = img.getBoundingClientRect();
    return r.bottom > -innerHeight && r.top < innerHeight * 2 && r.width > 0;
  }

  function consider(img, force = false) {
    if (records.has(img)) return;
    if (!isCandidate(img, force)) return;
    enqueue(img);
  }

  function enqueue(img) {
    const rec = { src: srcOf(img), state: 'queued', wrap: null, items: null };
    records.set(img, rec);
    makeWrap(img, rec);
    setBadge(rec, '대기 중', 'mto-wait');
    queue.push(img);
    startLoop();
    pump();
  }

  function pump() {
    const max = Math.max(1, settings?.concurrency || 2);
    while (running < max && queue.length) {
      const img = queue.shift();
      const rec = records.get(img);
      if (!rec || rec.state !== 'queued') continue;
      running++;
      process(img, rec).finally(() => { running--; pump(); updateProgress(); });
    }
    updateProgress();
  }

  /* ---------------- 번역 요청 ---------------- */

  function sameOriginDataUrl(img) {
    const c = document.createElement('canvas');
    c.width = img.naturalWidth; c.height = img.naturalHeight;
    c.getContext('2d').drawImage(img, 0, 0);
    return c.toDataURL('image/jpeg', 0.92);
  }

  async function process(img, rec) {
    rec.state = 'working';
    setBadge(rec, '번역 중…', 'mto-wait');
    const src = rec.src;
    try {
      let res;
      if (src.startsWith('blob:') || src.startsWith('data:')) {
        let dataUrl = null;
        try { dataUrl = sameOriginDataUrl(img); } catch { /* 막힘 */ }
        res = dataUrl
          ? await send({ type: 'translateData', key: src.startsWith('data:') ? 'data:' + src.length + src.slice(-64) : src, dataUrl })
          : { needCapture: true };
      } else {
        res = await send({ type: 'translateUrl', src });
      }
      if (res?.needCapture) res = await captureTranslate(img, src);
      if (!res || res.error) throw new Error(res?.error || '알 수 없는 오류');
      if (records.get(img) !== rec || srcOf(img) !== src) return; // 그 사이 이미지가 바뀜
      rec.items = res.items;
      rec.state = 'done';
      renderItems(img, rec);
    } catch (e) {
      rec.state = 'error';
      rec.error = e.message || String(e);
      setBadge(rec, '번역 실패 · 다시 시도', 'mto-err', rec.error);
      if (/API 키/.test(rec.error)) showToast(rec.error);
    }
  }

  // 사이트가 이미지 직접 다운로드를 막을 때: 화면을 캡처해서 그 부분만 잘라 번역
  function captureTranslate(img, src) {
    const job = captureChain.then(() => doCapture(img, src));
    captureChain = job.catch(() => {});
    return job;
  }

  async function doCapture(img, src) {
    const sx = scrollX, sy = scrollY;
    root.style.visibility = 'hidden';
    toast.style.visibility = 'hidden';
    const all = [];
    try {
      const vh = innerHeight;
      let r = img.getBoundingClientRect();
      const tall = r.height > vh * 0.95;
      img.scrollIntoView({ block: tall ? 'start' : 'center', inline: 'nearest' });
      await sleep(400);
      const H = img.getBoundingClientRect().height;
      let covered = 0;
      for (let guard = 0; guard < 40; guard++) {
        r = img.getBoundingClientRect();
        const top = Math.max(0, r.top), bottom = Math.min(vh, r.bottom);
        const left = Math.max(0, r.left), right = Math.min(innerWidth, r.right);
        if (bottom - top > 10 && right - left > 10) {
          const res = await send({
            type: 'translateCapture',
            clip: { x: left, y: top, w: right - left, h: bottom - top },
            dpr: devicePixelRatio,
          });
          if (res?.error) throw new Error(res.error);
          for (const it of res.items || []) {
            const [y0, x0, y1, x1] = it.box;
            const mapY = v => ((top - r.top + (v / 1000) * (bottom - top)) / r.height) * 1000;
            const mapX = v => ((left - r.left + (v / 1000) * (right - left)) / r.width) * 1000;
            all.push({ ...it, box: [mapY(y0), mapX(x0), mapY(y1), mapX(x1)] });
          }
          covered = bottom - r.top;
        }
        if (covered >= H - 5) break;
        const before = scrollY;
        window.scrollBy(0, vh * 0.85);
        await sleep(350);
        if (scrollY === before) break; // 더 내려갈 수 없음
      }
    } finally {
      window.scrollTo(sx, sy);
      root.style.visibility = '';
      toast.style.visibility = '';
    }
    const items = dedupe(all);
    send({ type: 'cachePut', src, items });
    return { items };
  }

  function overlapRatio(a, b) {
    const y0 = Math.max(a[0], b[0]), x0 = Math.max(a[1], b[1]);
    const y1 = Math.min(a[2], b[2]), x1 = Math.min(a[3], b[3]);
    const inter = Math.max(0, y1 - y0) * Math.max(0, x1 - x0);
    const area = r => Math.max(1, (r[2] - r[0]) * (r[3] - r[1]));
    return inter / Math.min(area(a), area(b));
  }
  function dedupe(items) {
    const out = [];
    const area = r => (r[2] - r[0]) * (r[3] - r[1]);
    for (const it of items) {
      const i = out.findIndex(o => overlapRatio(o.box, it.box) > 0.6);
      if (i === -1) out.push(it);
      else if (area(it.box) > area(out[i].box)) out[i] = it;
    }
    return out;
  }

  /* ---------------- 화면에 그리기 ---------------- */

  function makeWrap(img, rec) {
    const wrap = document.createElement('div');
    wrap.className = 'mto-wrap';
    root.appendChild(wrap);
    rec.wrap = wrap;
    rec.fitW = 0; rec.fitH = 0;
    position(img, rec);
  }

  function setBadge(rec, text, cls, title) {
    if (!rec.wrap) return;
    let b = rec.wrap.querySelector('.mto-badge');
    if (!b) { b = document.createElement('div'); rec.wrap.appendChild(b); }
    b.className = 'mto-badge ' + (cls || '');
    b.textContent = text;
    b.title = title || '';
    b.onclick = null;
    if (cls === 'mto-err') {
      b.onclick = e => {
        e.stopPropagation(); e.preventDefault();
        const img = [...records.entries()].find(([, r]) => r === rec)?.[0];
        if (!img) return;
        rec.wrap.remove();
        records.delete(img);
        enqueue(img);
      };
    }
  }

  const NUMS = '①②③④⑤⑥⑦⑧⑨⑩⑪⑫⑬⑭⑮⑯⑰⑱⑲⑳';
  const num = i => (i < NUMS.length ? NUMS[i] : `(${i + 1})`);

  // 이미지 바로 아래에 번역문 블록을 넣을 위치 (이미지만 감싸는 링크/틀이 있으면 그 바깥)
  function belowAnchor(img) {
    let a = img;
    while (a.parentElement && a.parentElement !== document.body
      && a.parentElement.children.length === 1
      && !/^(LI|TD|BODY|MAIN|ARTICLE|SECTION)$/.test(a.parentElement.tagName)) a = a.parentElement;
    return a;
  }

  function renderBelow(img, rec) {
    const wrap = rec.wrap;
    wrap.innerHTML = '';
    rec.below?.remove();
    if (!rec.items.length) {
      setBadge(rec, '글자 없음', 'mto-none');
      setTimeout(() => wrap.querySelector('.mto-none')?.remove(), 2000);
      return;
    }
    rec.items.forEach((it, i) => {
      const [y0, , , x1] = it.box;
      const mk = document.createElement('div');
      mk.className = 'mto-mark';
      mk.textContent = i + 1;
      mk.style.left = Math.min(97, x1 / 10) + '%';
      mk.style.top = Math.max(0, y0 / 10) + '%';
      mk.title = it.text;
      wrap.appendChild(mk);
    });
    const box = document.createElement('div');
    box.className = 'mto-below';
    const w = img.getBoundingClientRect().width;
    if (w > 0) box.style.maxWidth = Math.round(w) + 'px';
    rec.items.forEach((it, i) => {
      const line = document.createElement('div');
      line.className = 'mto-line';
      const n = document.createElement('span');
      n.className = 'mto-num';
      n.textContent = num(i);
      const t = document.createElement('span');
      t.textContent = it.tr;
      line.append(n, t);
      line.title = '원문: ' + it.text;
      line.addEventListener('click', e => { // 누르면 원문 보기 전환
        e.stopPropagation();
        const showing = line.dataset.orig === '1';
        t.textContent = showing ? it.tr : it.text;
        line.dataset.orig = showing ? '' : '1';
        line.classList.toggle('mto-orig', !showing);
      });
      box.appendChild(line);
    });
    belowAnchor(img).insertAdjacentElement('afterend', box);
    rec.below = box;
  }

  function renderItems(img, rec) {
    if ((settings?.displayMode || 'below') === 'below') { renderBelow(img, rec); return; }
    const wrap = rec.wrap;
    wrap.innerHTML = '';
    if (!rec.items.length) {
      setBadge(rec, '글자 없음', 'mto-none');
      setTimeout(() => wrap.querySelector('.mto-none')?.remove(), 2000);
      return;
    }
    for (const it of rec.items) {
      const [y0, x0, y1, x1] = it.box;
      const box = document.createElement('div');
      box.className = 'mto-box';
      box.dataset.l = x0 / 10; box.dataset.t = y0 / 10;
      box.dataset.w = Math.max(1, (x1 - x0) / 10); box.dataset.h = Math.max(1, (y1 - y0) / 10);
      const span = document.createElement('span');
      span.textContent = it.tr;
      box.appendChild(span);
      box.title = `원문: ${it.text}\n(클릭하면 원문 보기/번역 보기 전환)`;
      box.addEventListener('click', e => {
        e.stopPropagation(); e.preventDefault();
        box.classList.toggle('mto-peek');
      });
      wrap.appendChild(box);
    }
    rec.fitW = 0; // 다음 프레임에 글자 크기 맞춤
    position(img, rec);
  }

  // 말풍선 크기에 맞춰 글자 크기 조절. 안 들어가면 칸을 조금씩 넓힘.
  function fitBoxes(rec, W, H) {
    const maxFont = Math.max(12, Math.min(26, W / 26));
    for (const box of rec.wrap.querySelectorAll('.mto-box')) {
      let l = +box.dataset.l, t = +box.dataset.t, w = +box.dataset.w, h = +box.dataset.h;
      // 세로쓰기 말풍선처럼 좁고 긴 칸은 미리 조금 넓혀 둠
      const pxW = (w / 100) * W, pxH = (h / 100) * H;
      if (pxW < pxH * 0.55) {
        const nw = Math.min(pxH * 0.7, pxW * 1.8) / W * 100;
        l -= (nw - w) / 2; w = nw;
      }
      let fits = false;
      for (let grow = 0; grow < 6 && !fits; grow++) {
        const cl = Math.max(0, Math.min(100 - w, l));
        box.style.left = cl + '%'; box.style.top = t + '%';
        box.style.width = Math.min(100, w) + '%'; box.style.height = h + '%';
        for (let fs = maxFont; fs >= 9; fs -= 1) {
          box.style.fontSize = fs + 'px';
          if (box.scrollHeight <= box.clientHeight + 1 && box.scrollWidth <= box.clientWidth + 1) { fits = true; break; }
        }
        if (!fits) { l -= w * 0.1; w *= 1.2; h *= 1.1; t -= h * 0.04; }
      }
    }
  }

  function contentRect(img, r) {
    // object-fit: contain 이미지면 실제 그림 영역만 계산
    const fit = getComputedStyle(img).objectFit;
    if (fit !== 'contain' && fit !== 'scale-down') return r;
    const ir = img.naturalWidth / img.naturalHeight, br = r.width / r.height;
    let w = r.width, h = r.height;
    if (ir > br) h = w / ir; else w = h * ir;
    return { left: r.left + (r.width - w) / 2, top: r.top + (r.height - h) / 2, width: w, height: h, bottom: r.top + (r.height + h) / 2 };
  }

  function position(img, rec) {
    const r0 = img.getBoundingClientRect();
    const r = contentRect(img, r0);
    const off = r.width < 2 || r0.bottom < -100 || r0.top > innerHeight + 100;
    const wrap = rec.wrap;
    if (off) { wrap.style.display = 'none'; return; }
    wrap.style.display = '';
    wrap.style.transform = `translate(${r.left}px, ${r.top}px)`;
    wrap.style.width = r.width + 'px';
    wrap.style.height = r.height + 'px';
    if (rec.state === 'done' && (Math.abs(rec.fitW - r.width) > 2 || Math.abs(rec.fitH - r.height) > 2)) {
      rec.fitW = r.width; rec.fitH = r.height;
      fitBoxes(rec, r.width, r.height);
    }
  }

  function startLoop() {
    if (loopOn) return;
    loopOn = true;
    const tick = () => {
      for (const [img, rec] of records) {
        if (!img.isConnected) { rec.wrap?.remove(); rec.below?.remove(); records.delete(img); continue; }
        if (srcOf(img) !== rec.src && rec.state !== 'working') {
          // 같은 자리에 다음 페이지가 뜨는 뷰어 대응
          rec.wrap?.remove(); rec.below?.remove(); records.delete(img);
          if (auto) setTimeout(() => consider(img), 50);
          continue;
        }
        if (rec.wrap) position(img, rec);
      }
      if (records.size) requestAnimationFrame(tick); else loopOn = false;
    };
    requestAnimationFrame(tick);
  }

  /* ---------------- 자동 번역 (스크롤하면 계속) ---------------- */

  function onLoadCapture(e) {
    const img = e.target;
    if (auto && img instanceof HTMLImageElement && nearViewport(img)) setTimeout(() => consider(img), 30);
  }

  let scanTimer = null;
  function scan() {
    if (!auto) return;
    for (const img of document.images) {
      if (records.has(img)) continue;
      io.observe(img);
    }
  }
  const mo = new MutationObserver(() => {
    clearTimeout(scanTimer);
    scanTimer = setTimeout(scan, 300);
  });

  async function startAuto() {
    await loadSettings();
    auto = true;
    io = io || new IntersectionObserver(entries => {
      for (const en of entries) if (en.isIntersecting) consider(en.target);
    }, { rootMargin: '100% 0px 100% 0px' });
    scan();
    mo.observe(document.documentElement, { childList: true, subtree: true });
    document.addEventListener('load', onLoadCapture, true);
    showToast('자동 번역 켜짐 — 스크롤하면 계속 번역해요');
    setTimeout(updateProgress, 2600);
  }

  function stopAuto() {
    auto = false;
    io?.disconnect();
    mo.disconnect();
    document.removeEventListener('load', onLoadCapture, true);
    for (const img of queue) { const rec = records.get(img); rec?.wrap?.remove(); records.delete(img); }
    queue = [];
    showToast('자동 번역 꺼짐');
  }

  function clearAll() {
    stopAuto();
    for (const rec of records.values()) { rec.wrap?.remove(); rec.below?.remove(); }
    records.clear();
    showToast('번역을 지웠어요');
  }

  function setVisible(v) {
    visible = v;
    root.style.display = v ? '' : 'none';
    document.documentElement.classList.toggle('mto-hidden', !v);
    showToast(v ? '번역 보이기' : '번역 숨김 (Alt+Shift+H로 다시 보이기)');
  }

  async function translateOne(src) {
    await loadSettings();
    const img = [...document.images].find(i => srcOf(i) === src || i.src === src);
    if (!img) { showToast('이미지를 찾지 못했어요'); return; }
    const old = records.get(img);
    if (old) { old.wrap?.remove(); old.below?.remove(); records.delete(img); }
    if (!isCandidate(img, true)) { showToast('이미지가 아직 다 불러와지지 않았어요'); return; }
    enqueue(img);
  }

  // 설정의 '자동 번역 사이트'에 있으면 들어오자마자 시작
  (async () => {
    try {
      await loadSettings();
      const host = location.hostname;
      const list = String(settings.autoSites || '').split(/\s+/).filter(Boolean);
      if (list.some(h => host === h || host.endsWith('.' + h))) startAuto();
    } catch { /* 확장 프로그램이 막힌 페이지 */ }
  })();

  /* ---------------- 메시지 ---------------- */

  chrome.runtime.onMessage.addListener((msg, _sender, sendResponse) => {
    (async () => {
      switch (msg.action) {
        case 'ping': return { ok: true };
        case 'status': break;
        case 'toggleAuto': auto ? stopAuto() : await startAuto(); break;
        case 'start': if (!auto) await startAuto(); break;
        case 'stop': if (auto) stopAuto(); break;
        case 'toggleVisible': setVisible(!visible); break;
        case 'clear': clearAll(); break;
        case 'translateOne': await translateOne(msg.src); break;
      }
      let done = 0;
      for (const r of records.values()) if (r.state === 'done') done++;
      return { ok: true, auto, visible, done, busy: running + queue.length };
    })().then(sendResponse);
    return true;
  });
})();
