/* =====================================================================
   VyznIntro — "focus and open" intro.
   The mark draws in, the camera dives into the focal beam, the beam
   stretches into a horizon of light, and the screen opens along it
   like an eye/aperture to reveal the app underneath.

   Drop this <script> (plus the .vz-* CSS above) into the web frontend,
   render the app underneath, then:
     await VyznIntro.play();          // options: { speed: 1, skippable: true }
   Animates transform/opacity only (plus one short glow), so it stays
   smooth in the Android TV WebView.
   ===================================================================== */
window.VyznIntro = (() => {
  const C = '#F5F5F7';

  const MARK = `
    <svg class="vz-mark" viewBox="0 40 300 300" fill="none" stroke="${C}"
         stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
      <path class="vz-outer" d="M 20 60 L 150 320 L 280 60" stroke-width="14" pathLength="1"/>
      <path class="vz-core"  d="M 60 60 L 150 250 L 240 60" stroke-width="18" pathLength="1"/>
      <line class="vz-beam" x1="95" y1="130" x2="205" y2="130" stroke-width="10" pathLength="1"/>
    </svg>`;

  const WORD = `
    <svg class="vz-word" viewBox="-1 -1 95 22" fill="${C}" aria-hidden="true">
      <path d="M 0 0 L 2 0 L 10 18 L 18 0 L 20 0 L 11 20 L 9 20 Z"/>
      <path d="M 26 0 L 28 0 L 35 10 L 42 0 L 44 0 L 36 11 L 36 20 L 34 20 L 34 11 Z"/>
      <path d="M 50 0 L 68 0 L 68 2 L 53 18 L 68.5 18 L 68.5 20 L 50 20 L 50 18 L 65 2 L 50 2 Z"/>
      <path d="M 74 0 L 76 0 L 90 16.5 L 90 0 L 92 0 L 92 20 L 90 20 L 76 3.5 L 76 20 L 74 20 Z"/>
    </svg>`;

  function play({ speed = 1, skippable = true } = {}) {
    const reduce = matchMedia('(prefers-reduced-motion: reduce)').matches;

    const root = document.createElement('div');
    root.className = 'vz-intro';
    root.innerHTML = `
      <div class="vz-lid top"><div class="vz-edge"></div></div>
      <div class="vz-lid bot"><div class="vz-edge"></div></div>
      <div class="vz-haze"></div><div class="vz-horizon"></div>
      <div class="vz-glint"></div><div class="vz-glint"></div>
      <div class="vz-lockup">${MARK}${WORD}</div>`;
    document.body.appendChild(root);

    const $ = s => root.querySelector(s), $$ = s => [...root.querySelectorAll(s)];
    const lockup = $('.vz-lockup'), mark = $('.vz-mark'), word = $('.vz-word');
    const outer = $('.vz-outer'), core = $('.vz-core'), beam = $('.vz-beam');
    const letters = [...word.querySelectorAll('path')];
    const horizon = $('.vz-horizon'), haze = $('.vz-haze'), glints = $$('.vz-glint');
    const top = $('.vz-lid.top'), bot = $('.vz-lid.bot'), edges = $$('.vz-edge');

    const anims = [];
    // fill 'both' for the first animation of a property, 'forwards' for later ones on the same property
    const t = (el, frames, delay, duration, easing = 'linear', fill = 'both') => {
      const a = el.animate(frames, { delay: delay / speed, duration: duration / speed, easing, fill });
      anims.push(a); return a;
    };
    const inOut = 'cubic-bezier(.65,0,.35,1)', out = 'cubic-bezier(.16,1,.3,1)';
    const draw = (op) => [{ strokeDashoffset: 1, opacity: 0 }, { opacity: op, offset: 0.06 }, { strokeDashoffset: 0, opacity: op }];

    if (reduce) {
      [outer, core, beam].forEach((el, i) =>
        t(el, [{ strokeDashoffset: 0, opacity: 0 }, { strokeDashoffset: 0, opacity: [0.4, 1, 0.85][i] }], 100, 500));
      letters.forEach(l => t(l, [{ opacity: 0 }, { opacity: 1 }], 100, 500));
      t(root, [{ opacity: 1 }, { opacity: 0 }], 1600, 500);
    } else {
      // 1. Mark draws itself in.
      t(outer, draw(0.4), 200, 900, inOut);
      t(core, draw(1), 380, 850, inOut);
      t(beam, draw(0.85), 950, 450, out);

      // 2. Wordmark slides in, letter by letter.
      letters.forEach((l, i) =>
        t(l, [{ opacity: 0, transform: 'translateX(7px)' }, { opacity: 1, transform: 'translateX(0)' }], 750 + i * 90, 650, out));

      // 3. Glow pulse — the "scanning" moment.
      t(mark, [
        { filter: 'drop-shadow(0 0 0 rgba(255,255,255,0))' },
        { filter: 'drop-shadow(0 0 2.2vmin rgba(255,255,255,.6))', offset: 0.45 },
        { filter: 'drop-shadow(0 0 0 rgba(255,255,255,0))' }], 1250, 1000, 'ease-in-out');

      // 4. Wordmark tucks away; mark centres itself on the beam (beam sits 4.8vmin above the mark's centre).
      t(word, [{ opacity: 1, transform: 'translateX(0)' }, { opacity: 0, transform: 'translateX(-6vmin)' }], 2050, 420, 'ease-in');
      t(lockup, [{ transform: 'translate(-14.1vmin, 0)' }, { transform: 'translate(0, 4.8vmin)' }], 2050, 650, inOut);

      // 5. The dive: tiny pull-back, then zoom straight into the focal beam.
      t(mark, [
        { transform: 'scale(1)',   opacity: 1 },
        { transform: 'scale(.94)', offset: .18 },
        { transform: 'scale(2)',   offset: .5 },
        { transform: 'scale(6)',   offset: .72, opacity: 1 },
        { transform: 'scale(36)',  opacity: 0 }], 2550, 1100, 'linear');
      // The beam hands over to the horizon line as it widens.
      t(beam, [{ opacity: 0.85 }, { opacity: 0 }], 3200, 300, 'ease-in', 'forwards');

      // 6. Horizon of light stretches edge to edge, with two glints racing outward.
      t(horizon, [{ opacity: 0, transform: 'scaleX(.08)' }, { opacity: 1, transform: 'scaleX(1)' }], 3150, 700, out);
      t(haze, [{ opacity: 0, transform: 'scaleX(.1)' }, { opacity: 1, transform: 'scaleX(1)' }], 3200, 800, out);
      glints.forEach((g, i) => {
        const dir = i ? -1 : 1;
        t(g, [
          { opacity: 0, transform: 'translateX(0) scaleX(.4)' },
          { opacity: 1, offset: .2 },
          { opacity: 0, transform: `translateX(${dir * 55}vw) scaleX(1.4)` }], 3350, 800, 'cubic-bezier(.3,0,.2,1)');
      });

      // 7. Aperture opens along the horizon, revealing the app.
      const OPEN = 4150, OPEN_DUR = 900, openEase = 'cubic-bezier(.7,0,.2,1)';
      edges.forEach(e => t(e, [{ opacity: 1 }, { opacity: 1, offset: .5 }, { opacity: 0 }], OPEN, OPEN_DUR, 'linear', 'forwards'));
      t(horizon, [{ opacity: 1 }, { opacity: 0 }], OPEN, 120, 'linear', 'forwards');
      t(haze, [{ opacity: 1 }, { opacity: 0 }], OPEN, 500, 'ease-out', 'forwards');
      t(top, [{ transform: 'translateY(0)' }, { transform: 'translateY(-100%)' }], OPEN, OPEN_DUR, openEase);
      t(bot, [{ transform: 'translateY(0)' }, { transform: 'translateY(100%)' }], OPEN, OPEN_DUR, openEase);
    }

    return new Promise(resolve => {
      const done = () => {
        removeEventListener('keydown', skip, true);
        root.removeEventListener('pointerdown', skip);
        root.remove();
        resolve();
      };
      const skip = (e) => { e.preventDefault(); e.stopPropagation(); anims.forEach(a => a.finish()); };
      if (skippable) { addEventListener('keydown', skip, true); root.addEventListener('pointerdown', skip); }
      Promise.all(anims.map(a => a.finished)).then(done, done);
    });
  }

  return { play };
})();


/* ---------------------------------------------------------------------
   When to play it: in the TV app, on launch or when coming back to the
   app after being away a while. "Away" is measured from the last time the
   app was active (updated every minute while open, and when it's hidden).
   ?intro=1 forces it (handy for testing), ?intro=0 turns it off.
   --------------------------------------------------------------------- */
(function () {
  var AWAY_HOURS = 4;                        // how long counts as "a while"
  var KEY = 'vyzn:lastActive';
  var root = document.documentElement;
  var param = new URLSearchParams(location.search).get('intro');
  if (param === '0' || !root.classList.contains('tv-app') && param !== '1') return;

  var playing = false;
  function lastActive() { try { return Number(localStorage.getItem(KEY)) || 0; } catch (e) { return 0; } }
  function touch() { try { localStorage.setItem(KEY, String(Date.now())); } catch (e) {} }
  function awayLongEnough() { return Date.now() - lastActive() > AWAY_HOURS * 3600 * 1000; }
  function maybePlay(force) {
    if (playing || !(force || awayLongEnough())) { touch(); return; }
    playing = true;
    window.VyznIntro.play().then(function () { playing = false; touch(); });
  }

  maybePlay(param === '1');
  setInterval(function () { if (!document.hidden && !playing) touch(); }, 60000);
  document.addEventListener('visibilitychange', function () {
    if (document.hidden) touch();
    else maybePlay(false);
  });
  addEventListener('pagehide', touch);
})();
