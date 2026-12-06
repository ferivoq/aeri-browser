(() => {
  'use strict';
  const ease = 'cubic-bezier(.28,0,.26,1)';
  const reduced = window.matchMedia('(prefers-reduced-motion: reduce)');
  const faqGroups = document.querySelector('.faq-groups');
  if (faqGroups) {
    // Measure the closed questions and the largest answer at their real line
    // lengths. The inline disclosures can then use that space without moving the footer.
    function sizeFaq() {
      const sample = faqGroups.cloneNode(true);
      sample.style.minHeight = '';
      const items = [...sample.querySelectorAll('details')];
      for (const item of items) {
        item.removeAttribute('name');
        item.open = false;
      }
      const measure = document.createElement('div');
      measure.className = 'faq-measure';
      measure.inert = true;
      measure.setAttribute('aria-hidden', 'true');
      measure.append(sample);
      faqGroups.after(measure);
      const closed = sample.getBoundingClientRect().height;
      const rows = items.map(item => item.getBoundingClientRect().height);
      for (const item of items) item.open = true;
      const largest = Math.max(...items.map((item, i) => item.getBoundingClientRect().height - rows[i]));
      measure.remove();
      faqGroups.style.minHeight = Math.ceil(closed + largest) + 'px';
    }
    let width = faqGroups.clientWidth;
    new ResizeObserver(() => {
      if (width === faqGroups.clientWidth) return;
      width = faqGroups.clientWidth;
      sizeFaq();
    }).observe(faqGroups);
    document.addEventListener('aeri-reading-layout', sizeFaq);
    document.fonts?.addEventListener('loadingdone', sizeFaq);
    sizeFaq();
  }
  const move = (element, frames, duration = 420, extra = {}) => {
    if (!element || reduced.matches || !element.animate) return null;
    return element.animate(frames, { duration, easing: ease, ...extra });
  };
  const sectionLinks = [...document.querySelectorAll('.header nav a[href^="#"]:not([aria-current="page"])')];
  if (sectionLinks.length) {
    const destinations = sectionLinks.map(link => ({ link, section: document.getElementById(link.hash.slice(1)) }))
      .filter(item => item.section);
    let stops = [], end = 0, readingOffset = 0, visibleHeight = 0;
    let requested = location.hash, previousY = window.scrollY, active = null;
    function highlight(event) {
      if (!stops.length) return;
      const y = window.scrollY;
      let target = stops.find(stop => stop.link.hash === requested);
      if (target && event?.type === 'scroll') {
        const goal = Math.max(0, Math.min(end, target.top));
        if (Math.abs(y - goal) > Math.abs(previousY - goal) + .5) {
          target = null;
          requested = '';
        }
      }
      previousY = y;
      // Short sections near the footer can share a destination. Keep the chosen
      // one through layout changes (e.g. opening a FAQ answer) until scrolling away.
      let current = stops[0];
      if (target && target.top < y + visibleHeight && target.bottom > y) {
        current = target;
      } else if (y > 0 && y + 1 >= end) {
        current = stops[stops.length - 1];
      } else {
        for (const stop of stops) {
          if (stop.top > y + readingOffset + 1) break;
          current = stop;
        }
      }
      if (active === current.link) return;
      active?.removeAttribute('aria-current');
      active = current.link;
      active.setAttribute('aria-current', 'location');
    }
    function measureSections() {
      const root = document.documentElement;
      const inset = parseFloat(getComputedStyle(root).scrollPaddingTop) || 0;
      visibleHeight = root.clientHeight - inset;
      readingOffset = Math.min(64, visibleHeight * .1);
      stops = destinations.filter(({ section }) => section.getClientRects().length)
        .map(({ link, section }) => {
          const rect = section.getBoundingClientRect();
          const top = rect.top + window.scrollY - inset;
          return { link, top, bottom: top + rect.height };
        })
        .sort((a, b) => a.top - b.top);
      end = root.scrollHeight - root.clientHeight;
      highlight();
    }
    // Scroll events only compare cached positions; measure again on layout changes.
    const sizes = new ResizeObserver(measureSections);
    sizes.observe(document.body);
    destinations.forEach(({ section, link }) => {
      sizes.observe(section);
      link.addEventListener('click', event => {
        if (event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return;
        requested = link.hash;
        highlight();
      });
    });
    window.addEventListener('scroll', highlight, { passive: true });
    window.addEventListener('resize', measureSections);
    window.addEventListener('hashchange', () => { requested = location.hash; highlight(); });
    window.addEventListener('pageshow', () => { requested = location.hash; measureSections(); });
    measureSections();
  }
  const releaseBack = document.querySelector('[data-release-back]');
  if (releaseBack && window.navigation?.currentEntry) {
    // Return to the homepage entry that opened these notes, including its
    // scroll position. A direct visit keeps the ordinary homepage link.
    const navigation = window.navigation;
    const entries = navigation.entries().slice(0, navigation.currentEntry.index).reverse();
    const previous = entries.find(entry => entry.url && new URL(entry.url).pathname !== location.pathname);
    if (previous) {
      const url = new URL(previous.url);
      const home = new URL(releaseBack.href);
      if (url.origin === home.origin && (url.pathname === home.pathname || url.pathname === new URL('.', home).pathname)) {
        releaseBack.href = url.href;
        releaseBack.addEventListener('click', event => {
          if (event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return;
          event.preventDefault();
          navigation.traverseTo(previous.key).committed.catch(() => location.assign(releaseBack.href));
        });
      }
    }
  }
  const track = document.getElementById('capture-track');
  if (track) {
    let visible = false;
    let timer;
    function showClassic(classic) {
      track.dataset.bar = classic ? 'classic' : 'floating';
      track.children[0].setAttribute('aria-hidden', String(classic));
      track.children[1].setAttribute('aria-hidden', String(!classic));
    }
    function updateRotation() {
      clearInterval(timer);
      if (reduced.matches) showClassic(false);
      else if (visible && !document.hidden) {
        timer = setInterval(() => showClassic(track.dataset.bar !== 'classic'), 5000);
      }
    }
    const observer = new IntersectionObserver(([entry]) => {
      visible = entry.isIntersecting;
      updateRotation();
    });
    observer.observe(track);
    reduced.addEventListener('change', updateRotation);
    document.addEventListener('visibilitychange', updateRotation);
  }

  const sheet = document.getElementById('aeri-sheet');
  const rail = document.getElementById('shot-rail');
  if (rail) setupGallery(rail);

  function setupGallery(rail) {
    const gallery = rail.closest('.screenshots');
    const originals = [...rail.children];
    const tabs = gallery.querySelector('.shot-tabs');
    const buttons = [...tabs.querySelectorAll('[data-shot-select]')];
    const playback = gallery.querySelector('.shot-playback');
    const count = originals.length;
    if (count < 2) return;

    // Copies supply the neighbours at both ends. Only the original set is
    // exposed to assistive technology or included in the keyboard tab order.
    function copySet() {
      return originals.map(card => {
        const copy = card.cloneNode(true);
        copy.dataset.shotCopy = '';
        copy.setAttribute('aria-hidden', 'true');
        copy.querySelector('a').tabIndex = -1;
        return copy;
      });
    }
    rail.prepend(...copySet());
    rail.append(...copySet());
    const cards = [...rail.children];
    const position = index => cards[index].offsetLeft - (rail.clientWidth - cards[index].offsetWidth) / 2;
    const distance = index => Math.abs(rail.scrollLeft - position(index));
    function nearest(indices) {
      return indices.reduce((best, index) => distance(best) <= distance(index) ? best : index);
    }
    const indices = cards.map((_, index) => index);
    let selected = -1;
    let destination = null;
    let slideFrame = 0;
    let scrollFrame = 0;
    let settleTimer;
    let rotationTimer;
    let visible = false;
    let playing = !reduced.matches;
    let hovering = false;
    let keyboardFocus = false;
    let pointerDown = false;
    let mouseDrag = null;
    let suppressClick = false;

    function updateSelection(index, force = false) {
      const logical = index % count;
      if (logical === selected && !force) return;
      selected = logical;
      cards.forEach((card, i) => card.classList.toggle('is-active', i % count === selected));
      originals.forEach((card, i) => { card.querySelector('a').tabIndex = i === selected ? 0 : -1; });
      buttons.forEach((button, i) => button.setAttribute('aria-pressed', String(i === selected)));
      const button = buttons[selected];
      tabs.style.setProperty('--pill-x', `${button.offsetLeft}px`);
      tabs.style.setProperty('--pill-width', `${button.offsetWidth}px`);
      tabs.scrollTo({ left: button.offsetLeft - (tabs.clientWidth - button.offsetWidth) / 2, behavior: 'instant' });
    }
    function goTo(index, smooth = true) {
      cancelAnimationFrame(slideFrame);
      clearTimeout(settleTimer);
      destination = index;
      updateSelection(index);
      const target = position(index);
      const start = rail.scrollLeft;
      if (!smooth || reduced.matches || Math.abs(target - start) < 1) {
        rail.scrollTo({ left: target, behavior: 'instant' });
        rail.classList.remove('is-sliding');
        slideFrame = 0;
        return;
      }

      // Bound the travel time even when a tab selects a distant screenshot.
      rail.classList.add('is-sliding');
      const started = performance.now();
      function slide(now) {
        const progress = Math.min(1, Math.max(0, (now - started) / 180));
        const remaining = (1 - progress) ** 3;
        rail.scrollLeft = target + (start - target) * remaining;
        if (progress < 1) {
          slideFrame = requestAnimationFrame(slide);
        } else {
          slideFrame = 0;
          rail.classList.remove('is-sliding');
        }
      }
      slideFrame = requestAnimationFrame(slide);
    }
    function interruptSlide() {
      cancelAnimationFrame(slideFrame);
      slideFrame = 0;
      destination = null;
      rail.classList.remove('is-sliding');
    }
    function goToLogical(logical) {
      goTo(nearest([logical, logical + count, logical + count * 2]));
      scheduleRotation();
    }
    function step(delta) {
      const current = destination ?? nearest(indices);
      const next = current + delta;
      if (next < 0 || next >= cards.length) {
        goTo(count + current % count, false);
        goTo(count + current % count + delta);
      } else {
        goTo(next);
      }
    }
    function scheduleRotation() {
      clearTimeout(rotationTimer);
      if (!playing || !visible || document.hidden || sheet?.open || hovering || keyboardFocus || pointerDown) return;
      rotationTimer = setTimeout(() => {
        step(1);
        scheduleRotation();
      }, 2200);
    }
    function renderPlayback() {
      if (!playback) return;
      const label = playing ? 'Pause slideshow' : 'Play slideshow';
      playback.hidden = false;
      playback.setAttribute('aria-label', label);
      playback.title = label;
      playback.dataset.playing = String(playing);
    }
    function settle() {
      if (pointerDown || slideFrame) return;
      const current = nearest(indices);
      destination = null;
      updateSelection(current);
      // The middle copy has identical neighbours on both sides. Recentring
      // between gestures leaves the same pixels on screen for the next swipe.
      if (current < count || current >= count * 2) goTo(count + selected, false);
      scheduleRotation();
    }
    rail.addEventListener('scroll', () => {
      clearTimeout(rotationTimer);
      clearTimeout(settleTimer);
      settleTimer = setTimeout(settle, 160);
      if (scrollFrame || destination !== null) return;
      scrollFrame = requestAnimationFrame(() => {
        scrollFrame = 0;
        if (destination === null) updateSelection(nearest(indices));
      });
    }, { passive: true });

    buttons.forEach((button, i) => button.addEventListener('click', () => goToLogical(i)));
    tabs.addEventListener('focusin', event => {
      const button = event.target.closest('[data-shot-select]');
      if (!button) return;
      const left = button.offsetLeft;
      if (left < tabs.scrollLeft || left + button.offsetWidth > tabs.scrollLeft + tabs.clientWidth) {
        tabs.scrollTo({ left: left - (tabs.clientWidth - button.offsetWidth) / 2, behavior: 'instant' });
      }
    });
    rail.addEventListener('keydown', event => {
      switch (event.key) {
        case 'ArrowRight': step(1); break;
        case 'ArrowLeft': step(-1); break;
        case 'Home': goToLogical(0); break;
        case 'End': goToLogical(count - 1); break;
        default: return;
      }
      event.preventDefault();
      if (event.target !== rail) originals[selected].querySelector('a').focus({ preventScroll: true });
    });

    playback?.addEventListener('click', () => {
      playing = !playing;
      renderPlayback();
      scheduleRotation();
    });
    reduced.addEventListener('change', () => {
      if (reduced.matches && destination !== null) goTo(destination, false);
      playing = !reduced.matches;
      renderPlayback();
      scheduleRotation();
    });
    const stage = rail.parentElement;
    for (const surface of [stage, tabs]) {
      surface.addEventListener('pointerenter', event => {
        hovering = event.pointerType === 'mouse';
        scheduleRotation();
      });
      surface.addEventListener('pointerleave', () => { hovering = false; scheduleRotation(); });
    }
    gallery.addEventListener('focusin', event => {
      keyboardFocus = event.target !== playback && event.target.matches(':focus-visible');
      scheduleRotation();
    });
    gallery.addEventListener('focusout', event => {
      if (!gallery.contains(event.relatedTarget)) { keyboardFocus = false; scheduleRotation(); }
    });
    document.addEventListener('visibilitychange', scheduleRotation);
    if (sheet) new MutationObserver(scheduleRotation).observe(sheet, { attributes: true, attributeFilter: ['open'] });
    new IntersectionObserver(([entry]) => {
      visible = entry.intersectionRatio >= .2;
      scheduleRotation();
    }, { threshold: .2 }).observe(rail);

    // Touch uses native scrolling. For a mouse, follow the pointer and snap
    // on release without opening the screenshot that was dragged.
    cards.forEach(card => card.querySelectorAll('a, img').forEach(element => { element.draggable = false; }));
    rail.addEventListener('wheel', interruptSlide, { passive: true });
    rail.addEventListener('pointerdown', event => {
      if (!event.isPrimary || event.button !== 0) return;
      interruptSlide();
      pointerDown = true;
      keyboardFocus = false;
      scheduleRotation();
      if (event.pointerType === 'mouse') {
        mouseDrag = { x: event.clientX, left: rail.scrollLeft, start: nearest(indices), moved: false };
      }
    });
    rail.addEventListener('pointermove', event => {
      if (!mouseDrag) return;
      const dx = event.clientX - mouseDrag.x;
      if (!mouseDrag.moved && Math.abs(dx) < 7) return;
      if (!mouseDrag.moved) {
        mouseDrag.moved = true;
        rail.classList.add('is-dragging');
        rail.setPointerCapture(event.pointerId);
      }
      event.preventDefault();
      rail.scrollLeft = mouseDrag.left - dx;
    });
    function endPointer(event) {
      if (!event.isPrimary || !pointerDown) return;
      pointerDown = false;
      if (mouseDrag?.moved) {
        const index = event.type === 'pointercancel' ? mouseDrag.start : nearest(indices);
        suppressClick = true;
        setTimeout(() => { suppressClick = false; }, 0);
        goTo(index);
        rail.classList.remove('is-dragging');
      }
      mouseDrag = null;
      clearTimeout(settleTimer);
      settleTimer = setTimeout(settle, 160);
      scheduleRotation();
    }
    window.addEventListener('pointerup', endPointer);
    window.addEventListener('pointercancel', endPointer);
    rail.addEventListener('click', event => {
      if (suppressClick) { event.preventDefault(); event.stopImmediatePropagation(); }
    }, true);

    renderPlayback();
    goTo(count, false);
    new ResizeObserver(() => {
      updateSelection(count + selected, true);
      goTo(count + selected, false);
    }).observe(rail);
  }

  const featureButtons = [...document.querySelectorAll('.feature-toggle')];
  function updateFeatures() {
    const reading = document.documentElement.dataset.reader === 'true';
    for (const button of featureButtons) {
      const open = reading || button.closest('.feature-row').classList.contains('is-open');
      button.disabled = reading;
      button.setAttribute('aria-expanded', String(open));
      document.getElementById(button.getAttribute('aria-controls')).inert = !open;
    }
  }
  for (const button of featureButtons) {
    button.addEventListener('click', () => {
      const row = button.closest('.feature-row');
      const open = !row.classList.contains('is-open');
      button.closest('.feature-group').querySelector('.feature-row.is-open')?.classList.remove('is-open');
      row.classList.toggle('is-open', open);
      updateFeatures();
    });
  }
  updateFeatures();
  document.addEventListener('aeri-reader-change', updateFeatures);

  const sheetBody = document.getElementById('sheet-body');
  const sheetTitle = document.getElementById('sheet-title');
  const handle = document.getElementById('sheet-handle');
  const sheetEntries = new Map();
  let sheetMotion;
  let closing = false;
  let backRequested = false;
  let origin;
  const hideSheet = async () => {
    if (!sheet?.open || closing) return;
    closing = true;
    sheet.classList.add('is-closing');
    const from = getComputedStyle(sheet).transform;
    sheetMotion?.cancel();
    const motion = move(sheet, [{ transform: from === 'none' ? 'translateY(0)' : from }, { transform: 'translateY(110%)' }], 350);
    sheetMotion = motion;
    if (motion) await motion.finished.catch(() => {});
    if (sheetMotion !== motion) return;
    sheet.close(); sheet.style.transform = ''; closing = false;
  };
  const closeSheet = () => {
    if (closing || backRequested || !sheet?.open) return;
    if (sheetEntries.has(history.state?.aeriSheet)) {
      backRequested = true;
      history.back();
    } else {
      hideSheet();
    }
  };
  const openSheet = (title, content, trigger) => {
    if (!sheet) return;
    sheetMotion?.cancel();
    closing = false;
    sheet.classList.remove('is-closing');
    origin = trigger;
    sheetTitle.textContent = title;
    sheetBody.replaceChildren(content);
    sheet.style.transform = '';
    if (!sheet.open) sheet.showModal();
    document.body.classList.add('sheet-open');
    sheetBody.scrollTop = 0;
    sheetMotion = move(sheet, [{ transform: 'translateY(110%)' }, { transform: 'translateY(0)' }], 490);
  };
  function registerSheet(link, show) {
    if (!sheet) return;
    const key = link.getAttribute('href');
    if (!link.closest('[data-shot-copy]') && !sheetEntries.has(key)) sheetEntries.set(key, show);
    link.addEventListener('click', event => {
      if (event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return;
      event.preventDefault();
      if (sheet.open) return;
      history.pushState({ ...history.state, aeriSheet: key }, '');
      sheetEntries.set(key, show);
      show();
    });
  }
  document.querySelectorAll('[data-preview]').forEach(link => registerSheet(link, () => {
    const content = document.createDocumentFragment();
    const image = new Image(1272, 2800);
    image.alt = link.querySelector('img').alt;
    image.className = 'sheet-image';
    image.src = link.href;
    const full = document.createElement('a'); full.className = 'sheet-original'; full.href = link.href; full.target = '_blank'; full.rel = 'noopener'; full.textContent = 'Open full size';
    const copy = link.closest('[data-shot-copy]');
    const trigger = copy ? document.querySelector(`[data-shot-select="${copy.dataset.shotIndex}"]`) : link;
    content.append(image, full);
    openSheet(link.dataset.previewTitle, content, trigger);
  }));
  document.querySelectorAll('[data-info-sheet]').forEach(link => {
    const key = link.dataset.infoSheet;
    const template = document.getElementById(`${key}-template`);
    if (template) registerSheet(link, () => openSheet(key === 'install' ? 'Install Aeri' : 'AI features', template.content.cloneNode(true), link));
  });
  function restoreSheet() {
    backRequested = false;
    const show = sheetEntries.get(history.state?.aeriSheet);
    if (show) show();
    else hideSheet();
  }
  if (sheet) {
    window.addEventListener('popstate', restoreSheet);
    restoreSheet();
  }
  document.getElementById('sheet-done')?.addEventListener('click', closeSheet);
  sheet?.addEventListener('cancel', event => { event.preventDefault(); closeSheet(); });
  sheet?.addEventListener('close', () => { document.body.classList.remove('sheet-open'); origin?.focus({ preventScroll: true }); });
  sheet?.addEventListener('click', event => {
    if (event.target !== sheet) return;
    const r = sheet.getBoundingClientRect();
    if (event.clientX < r.left || event.clientX > r.right || event.clientY < r.top || event.clientY > r.bottom) closeSheet();
  });
  let drag;
  handle?.addEventListener('pointerdown', event => {
    if (closing || event.button !== 0) return;
    sheetMotion?.cancel();
    drag = { y: event.clientY, time: performance.now(), distance: 0 };
    handle.setPointerCapture(event.pointerId);
  });
  handle?.addEventListener('pointermove', event => {
    if (!drag) return;
    drag.distance = Math.max(0, event.clientY - drag.y);
    sheet.style.transform = `translateY(${drag.distance}px)`;
  });
  const finishDrag = (cancelled = false) => {
    if (!drag) return;
    const { distance, time } = drag; drag = null;
    if (!cancelled && (distance > 110 || distance > 40 && distance / Math.max(1, performance.now() - time) > .65)) { closeSheet(); return; }
    const animation = move(sheet, [{ transform: `translateY(${distance}px)` }, { transform: 'translateY(0)' }], 330);
    sheet.style.transform = '';
    sheetMotion = animation;
  };
  handle?.addEventListener('pointerup', () => finishDrag());
  handle?.addEventListener('pointercancel', () => finishDrag(true));

  /* Finite slide-in motion, with no background animation loops. */
  if (!reduced.matches) {
    move(document.querySelector('.brand'), [{ transform: 'translateY(-8px)' }, { transform: 'translateY(0)' }], 540);
    const hero = document.querySelector('.hero');
    if (hero && hero.getBoundingClientRect().top < innerHeight) {
      move(document.querySelector('.introduction'), [{ transform: 'translateY(26px)' }, { transform: 'translateY(0)' }], 640);
      move(document.querySelector('.app-stage'), [{ transform: 'translateY(34px) scale(.97)' }, { transform: 'translateY(0) scale(1)' }], 740);
    }
    if ('IntersectionObserver' in window) {
      const observer = new IntersectionObserver(entries => entries.forEach(entry => {
        if (!entry.isIntersecting) return;
        move(entry.target, [{ transform: 'translateY(28px)' }, { transform: 'translateY(0)' }], 650);
        observer.unobserve(entry.target);
      }), { threshold: .12 });
      document.querySelectorAll('[data-enter]').forEach(element => observer.observe(element));
    }
  }
})();
