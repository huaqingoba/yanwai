// Run after testDebugUnitTest; executes the production HTML/scripts using only Node built-ins.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { test } = require('node:test');

const fixtures = path.join(__dirname, '../../../build/safe-area-fixtures');
const read = name => fs.readFileSync(path.join(fixtures, name), 'utf8');

function page(skin, mode, ratio) {
    const html = read(`${skin}-${mode}.html`);
    const properties = new Map();
    const attributes = new Map();
    const root = {
        style: { setProperty: (name, value) => properties.set(name, value) },
        setAttribute: (name, value) => attributes.set(name, value),
        removeAttribute: name => attributes.delete(name),
    };
    // The head injection runs before body/hero/footer exist.
    const context = vm.createContext({ document: { documentElement: root }, window: { devicePixelRatio: ratio } });
    const run = script => vm.runInContext(script, context);
    const script = html.match(/<script>\s*(\(function \(\) \{\s*var root = document.documentElement;[\s\S]*?)<\/script>/)[1];
    run(script);
    return { html, properties, attributes, run };
}

for (const skin of ['classic', 'wrapped']) {
    test(`${skin}: first paint reserves the exact physical insets at every device pixel ratio`, () => {
        for (const ratio of [1, 2, 2.625, 3, 3.5, 4]) {
            const p = page(skin, 'fullscreen', ratio);
            assert.equal(p.attributes.get('data-report-safe-area'), skin);
            assert.ok(Math.abs(parseFloat(p.properties.get('--report-safe-top')) * ratio - 130) < 1e-9);
            assert.ok(Math.abs(parseFloat(p.properties.get('--report-safe-bottom')) * ratio - 72) < 1e-9);
        }
    });

    test(`${skin}: rotation replaces safe space and repeated exits restore the original CSS selectors`, () => {
        const p = page(skin, 'fullscreen', 3.5);
        const rotation = read(`${skin}-rotation.js`);
        const exit = read(`${skin}-exit.js`);
        for (let i = 0; i < 20; i++) {
            p.run(rotation);
            assert.equal(p.attributes.get('data-report-safe-area'), skin);
            assert.equal(parseFloat(p.properties.get('--report-safe-top')) * 3.5, 48);
            assert.equal(parseFloat(p.properties.get('--report-safe-bottom')) * 3.5, 96);
            p.run(exit);
            assert.equal(p.attributes.has('data-report-safe-area'), false);
            assert.equal(p.properties.get('--report-safe-top'), '0px');
            assert.equal(p.properties.get('--report-safe-bottom'), '0px');
        }
    });

    test(`${skin}: normal loading starts with zero extra space and late completion preserves an exit`, () => {
        const p = page(skin, 'normal', 3);
        assert.equal(p.attributes.has('data-report-safe-area'), false);
        assert.equal(p.properties.get('--report-safe-top'), '0px');
        assert.equal(p.properties.get('--report-safe-bottom'), '0px');
        p.run(read(`${skin}-rotation.js`));
        p.run(read(`${skin}-exit.js`));
        // onPageFinished replays the current exit script, never the loaded document's old insets.
        p.run(read(`${skin}-exit.js`));
        assert.equal(p.attributes.has('data-report-safe-area'), false);
        assert.equal(p.properties.get('--report-safe-top'), '0px');
        assert.equal(p.properties.get('--report-safe-bottom'), '0px');
    });
}

test('wrapped: the original full-width gradient stays at y=0 with safe space inside hero/footer', () => {
    const p = page('wrapped', 'fullscreen', 3.5);
    const gradient = p.html.match(/\.hero::before \{([^}]+)}/)[1];
    assert.match(gradient, /position: absolute/);
    assert.match(gradient, /inset: 0/);
    assert.equal((gradient.match(/radial-gradient/g) || []).length, 2);
    assert.match(p.html, /html, body, main.container \{ width: 100%; max-width: none; margin: 0; padding: 0; background: var\(--bg\); }/);
    assert.match(p.html, /html\[data-report-safe-area="wrapped"\] \.hero \{ padding-top: calc\(80px \+ var\(--report-safe-top\)\); }/);
    assert.match(p.html, /html\[data-report-safe-area="wrapped"\] \.footer \{ padding-bottom: calc\(32px \+ var\(--report-safe-bottom\)\); }/);
    assert.doesNotMatch(p.html, /html\[data-report-safe-area="wrapped"\] body/);
    assert.equal(p.html.slice(p.html.indexOf('</head>')), read('wrapped-normal.html').slice(read('wrapped-normal.html').indexOf('</head>')));
});
