(() => {
  'use strict';
  const root = document.documentElement;
  const key = 'aeri-site-appearance-v1';
  const oldKey = 'aeri-website-palette';
  const defaults = {
    palette: 'aeri', tint: '#b6a4b8', reader: false, font: 'original',
    size: 100, spacing: 'normal', width: 'normal',
  };
  const options = {
    palette: ['aeri', 'mint', 'light', 'sepia', 'rose', 'sky', 'sage', 'custom'],
    font: ['original', 'sans', 'serif', 'mono'],
    spacing: ['compact', 'normal', 'relaxed'],
    width: ['narrow', 'normal', 'wide'],
  };
  function validate(value) {
    const clean = { ...defaults };
    for (const [name, choices] of Object.entries(options)) {
      if (choices.includes(value?.[name])) clean[name] = value[name];
    }
    if (typeof value?.tint === 'string' && /^#[\da-f]{6}$/i.test(value.tint)) clean.tint = value.tint;
    if (Number.isInteger(value?.size)) clean.size = Math.min(135, Math.max(85, Math.round(value.size / 5) * 5));
    clean.reader = value?.reader === true;
    return clean;
  }
  let prefs = { ...defaults };
  function readSaved() {
    try {
      const raw = localStorage.getItem(key);
      return validate(raw === null ? { palette: localStorage.getItem(oldKey) } : JSON.parse(raw));
    } catch { return prefs; }
  }
  function save() {
    try {
      localStorage.setItem(key, JSON.stringify(prefs));
      localStorage.removeItem(oldKey);
    } catch { /* The controls also work for the current page without storage. */ }
  }

  function mix(a, b, weight) {
    return a.map((v, i) => Math.round(v + (b[i] - v) * weight));
  }
  function luminance(rgb) {
    const c = rgb.map(n => n / 255).map(v => v <= .04045 ? v / 12.92 : ((v + .055) / 1.055) ** 2.4);
    return c[0] * .2126 + c[1] * .7152 + c[2] * .0722;
  }
  function contrast(a, b) {
    const x = luminance(a), y = luminance(b);
    return (Math.max(x, y) + .05) / (Math.min(x, y) + .05);
  }
  function customColours(tint) {
    const paper = tint.slice(1).match(/../g).map(c => parseInt(c, 16));
    const white = [255, 255, 255], black = [0, 0, 0];
    const light = contrast(paper, black) >= contrast(paper, white);
    const ink = light ? black : white;
    const brighter = light ? white : black;
    const layer = step => {
      const shade = mix(paper, ink, step);
      return contrast(shade, ink) >= 5 ? shade : mix(paper, brighter, step);
    };
    const surface = layer(.045), group = layer(.085), field = layer(.14);
    function legible(weight) {
      let shade = mix(paper, ink, weight);
      while (weight < 1 && [paper, surface, group, field].some(bg => contrast(bg, shade) < 4.5)) {
        weight = Math.min(1, weight + .04);
        shade = mix(paper, ink, weight);
      }
      return shade;
    }
    const accent = legible(.85);
    const roles = {
      paper, surface, group, field, text: legible(.94), muted: legible(.74), subtle: legible(.65),
      rule: mix(paper, ink, .25), accent, 'on-accent': contrast(accent, white) >= contrast(accent, black) ? white : black,
      stage: layer(.19),
    };
    for (const [role, rgb] of Object.entries(roles)) {
      root.style.setProperty('--custom-' + role, '#' + rgb.map(c => c.toString(16).padStart(2, '0')).join(''));
    }
    root.style.setProperty('--custom-scheme', light ? 'light' : 'dark');
  }

  let renderedTint;
  let readingLayout;
  let syncPanel;
  function apply() {
    const readerChanged = root.dataset.reader !== String(prefs.reader);
    if (prefs.palette === 'custom' && renderedTint !== prefs.tint) {
      customColours(prefs.tint);
      renderedTint = prefs.tint;
    }
    for (const name of ['palette', 'font', 'spacing', 'width', 'reader']) root.dataset[name] = prefs[name];
    root.style.setProperty('--custom-tint', prefs.tint);
    root.style.setProperty('--reading-scale', String(prefs.size / 100));
    const paper = getComputedStyle(root).getPropertyValue('--paper').trim();
    if (paper) document.querySelector('meta[name="theme-color"]').content = prefs.palette === 'custom' ? prefs.tint : paper;
    syncPanel?.();
    if (readerChanged) document.dispatchEvent(new Event('aeri-reader-change'));
    const layout = [prefs.reader, prefs.font, prefs.size, prefs.spacing, prefs.width].join('/');
    if (layout !== readingLayout) {
      readingLayout = layout;
      document.dispatchEvent(new Event('aeri-reading-layout'));
    }
  }
  function change(values) {
    prefs = validate({ ...prefs, ...values });
    if (values.reader && location.hash === '#screenshots') history.replaceState(history.state, '', '#features');
    apply();
    save();
  }
  function restore() {
    prefs = readSaved();
    if (prefs.reader && location.hash === '#screenshots' && document.querySelector('.screenshots')) {
      prefs.reader = false;
      save();
    }
    apply();
  }
  prefs = readSaved();
  apply();
  window.addEventListener('pageshow', event => { if (event.persisted) restore(); });
  window.addEventListener('storage', event => {
    if (event.key === key || event.key === null) { prefs = readSaved(); apply(); }
  });

  document.addEventListener('DOMContentLoaded', () => {
    const menu = document.getElementById('appearance-menu');
    const toggle = document.getElementById('appearance-toggle');
    const exit = document.querySelector('[data-exit-reader]');
    const start = document.querySelector('[data-start-reader]');
    const openFromFeature = document.querySelector('[data-open-appearance]');
    const done = menu.querySelector('[data-appearance-close]');
    if (!done) return;
    let origin = toggle;
    function open(from) {
      origin = from;
      menu.hidden = false;
      toggle.setAttribute('aria-expanded', 'true');
      done.focus({ preventScroll: true });
    }
    function close(refocus) {
      menu.hidden = true;
      toggle.setAttribute('aria-expanded', 'false');
      if (refocus) (origin.closest('[inert], [hidden]') ? toggle : origin).focus({ preventScroll: true });
    }
    syncPanel = () => {
      for (const radio of menu.querySelectorAll('[name="palette"]')) radio.checked = radio.value === prefs.palette;
      for (const control of menu.querySelectorAll('[data-pref]')) {
        const name = control.dataset.pref;
        if (name === 'reader') control.checked = prefs.reader;
        else control.value = prefs[name];
      }
      menu.querySelector('[data-size-value]').value = prefs.size + '%';
      for (const button of menu.querySelectorAll('[data-size-step]')) {
        button.disabled = Number(button.dataset.sizeStep) < 0 ? prefs.size <= 85 : prefs.size >= 135;
      }
      exit.hidden = !prefs.reader;
      if (start) start.hidden = prefs.reader;
    };
    restore();
    toggle.closest('.appearance-control').hidden = false;
    if (openFromFeature) openFromFeature.hidden = false;
    toggle.addEventListener('click', () => menu.hidden ? open(toggle) : close(true));
    openFromFeature?.addEventListener('click', () => open(openFromFeature));
    start?.addEventListener('click', () => { change({ reader: true }); exit.focus({ preventScroll: true }); });
    exit.addEventListener('click', () => { change({ reader: false }); close(false); toggle.focus({ preventScroll: true }); });
    done.addEventListener('click', () => close(true));
    menu.addEventListener('change', ({ target }) => {
      if (target.name === 'palette') change({ palette: target.value });
      else if (target.dataset.pref) {
        const name = target.dataset.pref;
        change({ [name]: name === 'reader' ? target.checked : target.value });
      }
    });
    menu.querySelector('[data-pref="tint"]').addEventListener('input', event => change({ tint: event.target.value }));
    for (const step of menu.querySelectorAll('[data-size-step]')) {
      step.addEventListener('click', () => change({ size: prefs.size + Number(step.dataset.sizeStep) * 5 }));
    }
    menu.querySelector('[data-appearance-reset]').addEventListener('click', () => change(defaults));
    document.addEventListener('click', event => {
      const link = event.target.closest('a[href]');
      if (prefs.reader && link?.hash === '#screenshots' && !event.ctrlKey && !event.metaKey && !event.shiftKey && !event.altKey) change({ reader: false });
      if (!menu.hidden && !menu.contains(event.target) && !event.target.closest('#appearance-toggle,[data-open-appearance]')) close(false);
    });
    document.addEventListener('keydown', event => {
      if (!menu.hidden && event.key === 'Escape' && !event.defaultPrevented) {
        event.preventDefault();
        close(true);
      }
    });
    document.addEventListener('focusin', event => {
      if (!menu.hidden && event.target !== toggle && !menu.contains(event.target)) close(false);
    });
    window.addEventListener('hashchange', () => {
      if (prefs.reader && location.hash === '#screenshots') {
        change({ reader: false });
        document.querySelector('.screenshots')?.scrollIntoView();
      }
    });
  });
})();
