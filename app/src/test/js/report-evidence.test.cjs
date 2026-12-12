// Run after testDebugUnitTest: node --test app/src/test/js/report-evidence.test.cjs
// Uses the actual exported HTML fixtures and Node built-ins; no browser packages or network.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { test } = require('node:test');

const first = '9007199254740993';
const second = '9007199254740994';
const fixtureDir = path.join(__dirname, '../../../build/evidence-fixtures');

class Element {
    constructor(id = '', reference = false) {
        this.id = id;
        this.reference = reference;
        this.listeners = new Map();
        this.attributes = {};
        this.textContent = '';
        this.hidden = false;
        this.parentElement = null;
    }
    addEventListener(type, handler, options) {
        if (!this.listeners.has(type)) this.listeners.set(type, []);
        this.listeners.get(type).push({ handler, options });
    }
    getAttribute(name) { return this.attributes[name] ?? null; }
    closest(selector) {
        if (selector === '.evidence-id' && this.reference) return this;
        return this.parentElement?.closest(selector) ?? null;
    }
    dispatch(type, event = {}) {
        const value = { target: this, defaultPrevented: false, prevented: 0, ...event,
            preventDefault() { this.defaultPrevented = true; this.prevented++; } };
        for (const { handler } of this.listeners.get(type) ?? []) handler(value);
        return value;
    }
}

function page(skin, state = 'current', { corrupt = false } = {}) {
    const html = fs.readFileSync(path.join(fixtureDir, `${skin}-${state}.html`), 'utf8');
    const json = html.match(/<script type="application\/json" id="evidence-data">([\s\S]*?)<\/script>/)[1];
    const script = html.match(/<script id="evidence-interaction">([\s\S]*?)<\/script>/)[1];
    const elements = Object.fromEntries(['evidence-overlay', 'evidence-close', 'evidence-title', 'evidence-meta',
        'evidence-text', 'evidence-truncated', 'evidence-data'].map(id => [id, new Element(id)]));
    elements['evidence-data'].textContent = corrupt ? 'invalid JSON' : json;
    elements['evidence-overlay'].hidden = true;
    const document = new Element('document');
    document.getElementById = id => elements[id];
    const outside = new Element('ordinary-button');
    document.activeElement = outside;
    for (const element of [...Object.values(elements), outside]) {
        // Catch an unsafe rendering regression even though this is a DOM double.
        Object.defineProperty(element, 'innerHTML', { set() { throw new Error('HTML injection'); } });
        element.focus = options => { element.focusOptions = options; document.activeElement = element; };
    }
    const refs = {};
    for (const id of [first, second, 'supported', 'items', 'toString', '__proto__']) {
        const node = new Element(id, true);
        node.attributes['data-msg-id'] = id;
        refs[id] = node;
    }
    const window = new Element('window');
    let now = 10000;
    class Clock extends Date { static now() { return now; } }
    vm.runInNewContext(script, { document, window, Date: Clock });
    const mouse = (type, target = refs[first], x = 50, y = 60, button = 0) =>
        document.dispatch(type, { target, clientX: x, clientY: y, button });
    const touch = (type, target = refs[first], x = 50, y = 60, extra = {}) => {
        const point = { clientX: x, clientY: y };
        return document.dispatch(type, { target, touches: type === 'touchend' ? [] : [point], changedTouches: [point], ...extra });
    };
    return { html, json, elements, document, window, outside, refs, mouse, touch,
        advance(ms) { now += ms; },
        hold(kind = 'mouse', target = refs[first], ms = 400) {
            if (kind === 'mouse') { mouse('mousedown', target); now += ms; mouse('mouseup', target); }
            else { touch('touchstart', target); now += ms; touch('touchend', target); }
        },
        get open() { return !elements['evidence-overlay'].hidden; },
        get text() { return elements['evidence-text'].textContent; },
        get meta() { return elements['evidence-meta'].textContent; }
    };
}

for (const skin of ['classic', 'wrapped']) {
    test(`${skin}: exported HTML includes escaped, parseable evidence and an offline responsive popup`, () => {
        const p = page(skin);
        const payload = JSON.parse(p.json);
        assert.equal(payload.supported, true);
        const message = payload.items[first];
        assert.ok(message.text.startsWith('</script> "原文"\n'));
        assert.equal(Array.from(message.text).length, 300);
        assert.equal(message.truncated, true);
        assert.ok(!p.json.includes('<'));
        assert.ok(!/https?:\/\/|file:\/\/\/android_asset\/|<script src=/i.test(p.html));
        for (const css of ['position:fixed', 'align-items:flex-end', '@media(min-width:640px)', 'align-items:center',
            'white-space:nowrap', 'white-space:pre-wrap', '-webkit-touch-callout:none']) assert.ok(p.html.includes(css), css);
        assert.ok(p.html.includes(skin === 'wrapped' ? '--evidence-bg:#181322' : 'prefers-color-scheme:dark'));
    });

    test(`${skin}: mouse hold opens only at 400ms and preserves full string IDs, text and time`, () => {
        const p = page(skin);
        p.hold('mouse', p.refs[first], 399);
        assert.equal(p.open, false);
        p.hold();
        assert.equal(p.open, true);
        assert.equal(p.elements['evidence-title'].textContent, `消息原文 #${first}`);
        assert.equal(p.text, JSON.parse(p.json).items[first].text);
        assert.match(p.meta, /^小林 · \d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$/);
        assert.equal(p.elements['evidence-truncated'].hidden, false);
        assert.equal(p.document.activeElement, p.elements['evidence-close']);
        assert.equal(p.elements['evidence-close'].focusOptions.preventScroll, true);
    });

    test(`${skin}: touch hold leaves all touch events passive and ignores synthetic mouse events`, () => {
        const p = page(skin);
        assert.equal(p.touch('touchstart').defaultPrevented, false);
        p.advance(400);
        assert.equal(p.touch('touchend').defaultPrevented, false);
        assert.equal(p.open, true);
        p.elements['evidence-close'].dispatch('click');
        p.hold('mouse');
        assert.equal(p.open, false);
        for (const type of ['touchstart', 'touchmove', 'touchend', 'touchcancel']) {
            assert.ok(p.document.listeners.get(type).every(({ options }) => options.passive === true));
        }
        p.advance(1001);
        p.hold();
        assert.equal(p.open, true);
    });

    test(`${skin}: movement under 10px opens; 10px or a drag away and back cancels`, () => {
        for (const kind of ['mouse', 'touch']) {
            const start = kind === 'mouse' ? 'mousedown' : 'touchstart';
            const end = kind === 'mouse' ? 'mouseup' : 'touchend';
            const move = kind === 'mouse' ? 'mousemove' : 'touchmove';
            for (const [dx, dy, expected] of [[9, 0, true], [10, 0, false], [7, 8, false]]) {
                const p = page(skin);
                const send = p[kind];
                send(start); p.advance(500); send(end, p.refs[first], 50 + dx, 60 + dy);
                assert.equal(p.open, expected, `${kind} ${dx},${dy}`);
            }
            const p = page(skin);
            p[kind](start); p[kind](move, p.refs[first], 90, 60); p.advance(500); p[kind](end);
            assert.equal(p.open, false);
        }
    });

    test(`${skin}: scrolling, cancellation, blur, multi-touch and right mouse do not open a popup`, () => {
        for (const cancel of [p => p.document.dispatch('scroll'), p => p.window.dispatch('blur'),
            p => p.document.dispatch('touchcancel'), p => p.touch('touchstart', p.refs[first], 0, 0, { touches: [{}, {}] }),
            p => p.touch('touchmove', p.refs[first], 0, 0, { touches: [{}, {}] })]) {
            const p = page(skin);
            p.touch('touchstart'); cancel(p); p.advance(500); p.touch('touchend');
            assert.equal(p.open, false);
        }
        const p = page(skin);
        p.mouse('mousedown', p.refs[first], 50, 60, 2); p.advance(500); p.mouse('mouseup', p.refs[first], 50, 60, 2);
        assert.equal(p.open, false);
    });

    test(`${skin}: ordinary DOM clicks and context menus remain available; close and backdrop restore focus`, () => {
        const p = page(skin);
        p.hold('mouse', p.outside, 1000);
        assert.equal(p.open, false);
        assert.equal(p.document.dispatch('click', { target: p.outside }).defaultPrevented, false);
        assert.equal(p.document.dispatch('contextmenu', { target: p.outside }).defaultPrevented, false);
        assert.equal(p.document.dispatch('contextmenu', { target: p.refs[first] }).defaultPrevented, true);
        p.hold();
        p.elements['evidence-overlay'].dispatch('click', { target: p.elements['evidence-text'] });
        assert.equal(p.open, true);
        p.elements['evidence-overlay'].dispatch('click');
        assert.equal(p.open, false);
        assert.equal(p.document.activeElement, p.outside);
        assert.equal(p.outside.focusOptions.preventScroll, true);
        p.hold(); p.elements['evidence-close'].dispatch('click');
        assert.equal(p.open, false);
    });

    test(`${skin}: old reports, missing IDs, corrupt data and prototype names produce readable fallbacks`, () => {
        for (const kind of ['mouse', 'touch']) {
            for (const [state, supported, expected] of [
                ['legacy', false, '这份报告生成较早，重新生成后才能查看消息原文'],
                ['missing', true, '这条消息的原文未保存在报告中']
            ]) {
                const p = page(skin, state);
                assert.deepEqual(JSON.parse(p.json), { supported, items: {} });
                p.hold(kind);
                assert.equal(p.open, true);
                assert.equal(p.elements['evidence-title'].textContent, `消息原文 #${first}`);
                assert.equal(p.text, expected);
                assert.equal(p.meta, '');
                assert.equal(p.elements['evidence-truncated'].hidden, true);
            }
        }
        for (const id of [second, 'supported', 'items', 'toString', '__proto__']) {
            const p = page(skin);
            p.hold('mouse', p.refs[id]);
            assert.equal(p.text, '这条消息的原文未保存在报告中');
        }
        const p = page(skin, 'current', { corrupt: true });
        p.hold(); assert.equal(p.text, '这条消息的原文未保存在报告中');
    });

    test(`${skin}: opening a missing ID clears the previous snapshot and keeps later valid lookups working`, () => {
        const p = page(skin);
        p.hold();
        assert.equal(p.text, JSON.parse(p.json).items[first].text);
        assert.notEqual(p.meta, '');
        assert.equal(p.elements['evidence-truncated'].hidden, false);
        p.elements['evidence-close'].dispatch('click');
        p.hold('mouse', p.refs[second]);
        assert.equal(p.text, '这条消息的原文未保存在报告中');
        assert.equal(p.meta, '');
        assert.equal(p.elements['evidence-truncated'].hidden, true);
        p.elements['evidence-close'].dispatch('click');
        p.hold();
        assert.equal(p.text, JSON.parse(p.json).items[first].text);
        assert.equal(p.elements['evidence-truncated'].hidden, false);
    });

    test(`${skin}: keyboard access opens the same popup, traps focus and dismisses with Escape`, () => {
        const p = page(skin);
        assert.equal(p.document.dispatch('keydown', { target: p.refs[first], key: 'Enter' }).defaultPrevented, true);
        assert.equal(p.open, true);
        assert.equal(p.document.dispatch('keydown', { target: p.elements['evidence-close'], key: 'Tab' }).defaultPrevented, true);
        p.document.dispatch('keydown', { key: 'Escape' });
        assert.equal(p.open, false);
        assert.equal(p.document.activeElement, p.outside);
        assert.equal(p.document.dispatch('keydown', { target: p.outside, key: ' ' }).defaultPrevented, false);
    });
}
