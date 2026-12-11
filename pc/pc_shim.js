/* SamRemote 221 — version PC : remplace le pont Android par pywebview. */
(function () {
  var ready = false, queue = [];
  window.__wsOpen = false;
  function call(name, args) {
    if (ready && window.pywebview && window.pywebview.api) return window.pywebview.api[name].apply(null, args);
    queue.push([name, args]);
  }
  window.addEventListener('pywebviewready', function () {
    ready = true;
    var q = queue; queue = [];
    q.forEach(function (c) { window.pywebview.api[c[0]].apply(null, c[1]); });
  });
  window.Android = {
    connect: function (ip, n) { call('connect', [ip, n]); },
    wsConnect: function (ip, port, path) { call('wsConnect', [ip, port, path]); },
    disconnect: function () { window.__wsOpen = false; call('disconnect', []); },
    send: function (t) { call('send', [t]); },
    http: function (id, m, u, b) { call('http', [id, m, u, b]); },
    probe: function (ip) { call('probe', [ip]); },
    scan: function () { call('scan', []); },
    copy: function (t) { call('copy', [t]); },
    isOpen: function () { return !!window.__wsOpen; },
    localIp: function () { return ''; },
    haptic: function () {},
    gyro: function () {},
    voice: function () { window.onVoiceError && onVoiceError('Commande vocale disponible uniquement sur téléphone'); },
    setVolumeKeys: function () {},
    getVolumeKeys: function () { return false; }
  };

  /* Raccourcis clavier du PC */
  var MAP = {
    ArrowUp: 'KEY_UP', ArrowDown: 'KEY_DOWN', ArrowLeft: 'KEY_LEFT', ArrowRight: 'KEY_RIGHT',
    Enter: 'KEY_ENTER', Backspace: 'KEY_RETURN', Escape: 'KEY_EXIT',
    '+': 'KEY_VOLUP', '=': 'KEY_VOLUP', '-': 'KEY_VOLDOWN', PageUp: 'KEY_CHUP', PageDown: 'KEY_CHDOWN',
    m: 'KEY_MUTE', M: 'KEY_MUTE', h: 'KEY_CONTENTS', H: 'KEY_CONTENTS', s: 'KEY_SOURCE', S: 'KEY_SOURCE',
    i: 'KEY_INFO', I: 'KEY_INFO', g: 'KEY_GUIDE', G: 'KEY_GUIDE', ' ': 'KEY_PAUSE'
  };
  document.addEventListener('keydown', function (e) {
    var t = e.target && e.target.tagName;
    if (t === 'INPUT' || t === 'TEXTAREA' || t === 'SELECT' || e.ctrlKey || e.altKey || e.metaKey) return;
    var k = MAP[e.key] || (/^[0-9]$/.test(e.key) ? 'KEY_' + e.key : null);
    if (k && window.sendKey) { e.preventDefault(); window.sendKey(k); }
  });
})();
