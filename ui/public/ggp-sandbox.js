(function () {
  var uiObj = null;
  var lastLegacyCode = null;
  var lastLegals = null;
  var canonicalMap = {};
  var lastSentHeight = 0;
  var lastMeasuredAvailW = 0;
  var rafPending = false;
  var fitMode = 'width';

  function fitAndSendHeight() {
    rafPending = false;
    var stage = document.getElementById('ggp-board-stage');
    var root = document.getElementById('ggp-board-root');
    if (!stage || !root) return;

    if (fitMode === 'contain') {
      document.documentElement.classList.add('ggp-fit-contain');
      if (document.body) document.body.classList.add('ggp-fit-contain');

      var containW = Math.max(160, (document.documentElement.clientWidth || window.innerWidth || 320) - 24);
      var containH = Math.max(160, (document.documentElement.clientHeight || window.innerHeight || 320) - 24);
      root.style.transform = '';
      var containRect = root.getBoundingClientRect();
      var cNaturalW = Math.max(root.scrollWidth || 0, Math.ceil(containRect.width || 0));
      var cNaturalH = Math.max(root.scrollHeight || 0, Math.ceil(containRect.height || 0));

      root.style.transformOrigin = 'center center';
      if (cNaturalW > 0 && cNaturalH > 0) {
        var containScale = Math.max(0.25, Math.min(4, Math.min(containW / cNaturalW, containH / cNaturalH)));
        root.style.transform = Math.abs(containScale - 1) > 0.01 ? 'scale(' + containScale + ')' : '';
      } else {
        root.style.transform = '';
      }
      stage.style.height = '';
      return;
    }

    document.documentElement.classList.remove('ggp-fit-contain');
    if (document.body) document.body.classList.remove('ggp-fit-contain');

    var availW = Math.max(160, (document.documentElement.clientWidth || window.innerWidth || 320) - 16);
    var prevTransform = root.style.transform;
    root.style.transform = '';
    var rect = root.getBoundingClientRect();
    var naturalW = Math.max(root.scrollWidth || 0, Math.ceil(rect.width || 0));
    var naturalH = Math.max(root.scrollHeight || 0, Math.ceil(rect.height || 0));

    var scale = naturalW > availW ? Math.max(0.3, availW / naturalW) : 1;
    root.style.transformOrigin = 'top center';
    root.style.transform = scale < 1 ? 'scale(' + scale + ')' : '';
    if (prevTransform !== root.style.transform || lastMeasuredAvailW !== availW) {
      lastMeasuredAvailW = availW;
    }

    var scaledH = Math.ceil(naturalH * scale);
    stage.style.height = scaledH + 'px';
    var nextHeight = scaledH + 24;
    if (Math.abs(nextHeight - lastSentHeight) > 1) {
      lastSentHeight = nextHeight;
      parent.postMessage({ type: 'ggp:resize', height: nextHeight }, '*');
    }
  }

  function scheduleFit() {
    if (rafPending) return;
    rafPending = true;
    if (typeof requestAnimationFrame === 'function') {
      requestAnimationFrame(fitAndSendHeight);
    } else {
      setTimeout(fitAndSendHeight, 0);
    }
  }

  function tokenize(str) {
    var out = [];
    var i = 0;
    while (i < str.length) {
      var ch = str[i];
      if (ch === '(' || ch === ')') {
        out.push(ch);
        i++;
      } else if (ch === ',' || /\s/.test(ch)) {
        i++;
      } else {
        var end = i;
        while (end < str.length && !/[\s(),]/.test(str[end])) end++;
        out.push(str.slice(i, end));
        i = end;
      }
    }
    return out;
  }

  function parseSexp(str) {
    var tokens = tokenize(str);
    var stack = [[]];
    for (var i = 0; i < tokens.length; i++) {
      var tok = tokens[i];
      if (tok === '(') {
        var arr = [];
        stack[stack.length - 1].push(arr);
        stack.push(arr);
      } else if (tok === ')') {
        if (stack.length > 1) stack.pop();
      } else {
        stack[stack.length - 1].push(tok);
      }
    }
    return stack[0].length === 1 ? stack[0][0] : stack[0];
  }

  function toGdl(m) {
    if (typeof m === 'string') return m;
    if (!Array.isArray(m)) return String(m || '');
    var parts = [];
    for (var i = 0; i < m.length; i++) parts.push(toGdl(m[i]));
    return '( ' + parts.join(' ') + ' )';
  }

  function clearLegalHighlights() {
    var root = document.getElementById('ggp-board-root');
    if (!root) return;
    var prev = root.getElementsByClassName('ggp-legal-cell');
    while (prev.length > 0) {
      prev[0].style.cursor = '';
      prev[0].classList.remove('ggp-legal-cell');
    }
  }

  function attachLegals() {
    clearLegalHighlights();
    if (!Array.isArray(lastLegals) || lastLegals.length === 0) {
      scheduleFit();
      return;
    }
    if (uiObj && typeof uiObj.attach === 'function') {
      canonicalMap = {};
      var parsedLegals = [];
      for (var i = 0; i < lastLegals.length; i++) {
        var raw = String(lastLegals[i]);
        var parsed = parseSexp(raw);
        var key = Array.isArray(parsed) ? JSON.stringify(parsed) : String(parsed);
        canonicalMap[key] = raw;
        parsedLegals.push(parsed);
      }
      try {
        uiObj.attach({
          viz_div: document.getElementById('ggp-board-root'),
          legals: parsedLegals,
          selection_callback: function (move) {
            if (!move) {
              parent.postMessage({ type: 'ggp:selectMove', move: '' }, '*');
              return;
            }
            var key = Array.isArray(move) ? JSON.stringify(move) : String(move);
            var gdlMove = canonicalMap[key] || toGdl(move);
            var autoSubmit = false;
            try {
              if (typeof uiObj.getCellForMove === 'function' && uiObj.legalMapping) {
                var cid = uiObj.getCellForMove(move);
                var cellMoves = uiObj.legalMapping[cid];
                if (Array.isArray(cellMoves) && cellMoves.length === 1) {
                  autoSubmit = true;
                }
              }
            } catch (_err) {
              autoSubmit = false;
            }
            parent.postMessage({ type: autoSubmit ? 'ggp:submitMove' : 'ggp:selectMove', move: gdlMove }, '*');
          }
        });
        // Mark clickable cells with a clear visual highlight and pointer cursor
        try {
          var cells = document.getElementById('ggp-board-root').getElementsByClassName('cell');
          for (var c = 0; c < cells.length; c++) {
            if (uiObj.legalMapping && uiObj.legalMapping[cells[c].id]) {
              cells[c].style.cursor = 'pointer';
              cells[c].classList.add('ggp-legal-cell');
            }
          }
        } catch (_err2) {}
      } catch (err) {
        console.error('Sandboxed game UI attach error:', err);
      }
    } else if (window.viz && typeof window.viz.updateLegals === 'function') {
      window.viz.updateLegals(lastLegals);
    }
    scheduleFit();
  }

  function evalLegacyScript(code) {
    try {
      // Isolated inside opaque-origin sandbox; cannot access parent DOM, cookies, or auth tokens.
      var evaluated = null;
      try {
        evaluated = (0, eval)('(' + code + ')');
      } catch (_wrapErr) {
        evaluated = (0, eval)(code);
      }
      if (evaluated && typeof evaluated === 'object') {
        uiObj = evaluated;
      } else if (window.viz && typeof window.viz === 'object') {
        uiObj = window.viz;
      } else if (window.UserInterface && typeof window.UserInterface === 'object') {
        uiObj = window.UserInterface;
      }
      lastLegacyCode = code;
    } catch (err) {
      console.error('Sandboxed game script error:', err);
    }
  }

  window.addEventListener('load', scheduleFit);
  window.addEventListener('resize', scheduleFit);
  if (typeof ResizeObserver !== 'undefined') {
    new ResizeObserver(scheduleFit).observe(document.documentElement);
  }

  window.addEventListener('message', function (ev) {
    if (ev.source !== parent || !ev.data || typeof ev.data !== 'object') return;
    if (ev.data.type === 'ggp:render') {
      fitMode = ev.data.fitMode === 'contain' ? 'contain' : 'width';
      var root = document.getElementById('ggp-board-root');
      if (root && typeof ev.data.html === 'string') {
        // Parent sanitizes HTML via DOMPurify before sending across the sandbox boundary.
        root.innerHTML = ev.data.html;
        lastSentHeight = 0;
        var imgs = root.getElementsByTagName('img');
        for (var k = 0; k < imgs.length; k++) {
          if (!imgs[k].complete) {
            imgs[k].addEventListener('load', scheduleFit, { once: true });
            imgs[k].addEventListener('error', scheduleFit, { once: true });
          }
        }
      }
      if (ev.data.allowLegacyScript && typeof ev.data.legacyScript === 'string' && ev.data.legacyScript) {
        if (ev.data.legacyScript !== lastLegacyCode) {
          evalLegacyScript(ev.data.legacyScript);
        }
      } else {
        uiObj = null;
        lastLegacyCode = null;
      }
      lastLegals = Array.isArray(ev.data.legalMoves) ? ev.data.legalMoves : null;
      attachLegals();
      return;
    }
    if (ev.data.type === 'ggp:legacyScript' && typeof ev.data.code === 'string') {
      if (ev.data.code !== lastLegacyCode) {
        evalLegacyScript(ev.data.code);
      }
      attachLegals();
    }
    if (ev.data.type === 'ggp:legals' && Array.isArray(ev.data.moves)) {
      lastLegals = ev.data.moves;
      attachLegals();
    }
  });

  window.__ggpSelectMove = function (move) {
    if (typeof move === 'string') {
      parent.postMessage({ type: 'ggp:selectMove', move: move }, '*');
    }
  };

  parent.postMessage({ type: 'ggp:ready' }, '*');
  scheduleFit();
})();
