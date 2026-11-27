const $ = id => document.getElementById(id);
let tabId = null;
let host = '';

function render(st) {
  if (!st || st.error) {
    $('status').textContent = st?.error || '이 페이지에서는 사용할 수 없어요.';
    for (const id of ['auto', 'visible', 'clear']) $(id).disabled = true;
    return;
  }
  $('auto').textContent = st.auto ? '자동 번역 중지' : '이 페이지 번역 시작';
  $('auto').classList.toggle('on', st.auto);
  $('visible').textContent = st.visible ? '번역 숨기기' : '번역 보이기';
  $('status').textContent = st.busy
    ? `번역 중… ${st.busy}장 남음 · 완료 ${st.done}장`
    : (st.done ? `완료 ${st.done}장` : (st.auto ? '자동 번역 켜짐' : '대기 중'));
}

async function act(action) {
  const st = await chrome.runtime.sendMessage({ type: 'popup', tabId, action });
  render(st);
  return st;
}

(async () => {
  const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
  tabId = tab?.id;
  try { host = new URL(tab.url).hostname; } catch { host = ''; }
  const s = await chrome.runtime.sendMessage({ type: 'getSettings' });
  const on = String(s.autoSites || '').split(/\s+/).includes(host);
  renderSite(on);
  const hasKey = s.provider === 'claude' ? !!s.claudeKey : !!s.geminiKey;
  if (!hasKey) $('warn').style.display = 'block';
  await act('status');
})();

function renderSite(on) {
  $('site').textContent = on ? '✓ 이 사이트 자동 번역 중 (끄려면 누르기)' : '이 사이트는 항상 자동 번역';
  $('site').disabled = !host;
}
$('site').onclick = async () => {
  if (!host) return;
  const r = await chrome.runtime.sendMessage({ type: 'toggleSite', host });
  renderSite(r.on);
  if (r.on) act('start');
};
$('auto').onclick = () => act('toggleAuto');
$('visible').onclick = () => act('toggleVisible');
$('clear').onclick = () => act('clear');
$('options').onclick = () => chrome.runtime.openOptionsPage();
