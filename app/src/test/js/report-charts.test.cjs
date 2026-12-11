// Run with node --test app/src/test/js/report-charts.test.cjs; uses only Node's built-ins and bundled Chart.js.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { test } = require('node:test');
const Chart = require('../../main/assets/report/chart.umd.min.js');

const source = fs.readFileSync(path.join(__dirname, '../../main/java/dev/jev/wechatmood/report/ReportCharts.kt'), 'utf8');
const script = source.split('private const val script = """\n')[1].split('"""')[0];
const dayColors = { primary: '#20685C', accent: '#79520C', danger: '#9B3336', neutral: '#52655B',
    ink: '#182B24', line: '#D1DDD5', card: '#FCFEFC' };
const nightColors = { primary: '#8CD7C0', accent: '#EFD08E', danger: '#FFB4B0', neutral: '#ABBCB1',
    ink: '#E1EEE6', line: '#394B40', card: '#19251F' };

function fixture({ library = true, badCanvas = '', data = {} } = {}) {
    let colors = dayColors;
    let themeListener;
    const elements = { 'chart-fallback-notice': { hidden: false } };
    const payload = { otherLabel: '对方', days: Array.from({ length: 14 }, (_, i) => `2026-12-${String(i + 1).padStart(2, '0')}`),
        selfDaily: Array(13).fill(0).concat(5), otherDaily: Array(13).fill(0).concat(7), splitAvailable: true,
        share: [5, 7, 1], hours: Array(24).fill(0), timestamped: 13, total: 13, ...data };
    if (!data.hours) payload.hours[8] = 13;
    elements['report-chart-data'] = { textContent: JSON.stringify(payload) };
    for (const id of ['daily-canvas', 'sender-canvas', 'hourly-canvas']) {
        const classes = new Set();
        const details = { open: true };
        const figure = { classList: { add: name => classes.add(name) }, querySelector: () => details, classes, details };
        const frame = { hidden: true, parentElement: figure };
        const canvas = { id, width: 640, height: 240, parentElement: frame, drawCalls: 0 };
        const context = new Proxy({ canvas,
            measureText: text => ({ width: String(text).length * 7 }),
            getLineDash: () => [],
            stroke: () => canvas.drawCalls++, fill: () => canvas.drawCalls++, fillText: () => canvas.drawCalls++
        }, { get: (target, key) => key in target ? target[key] : () => {} });
        canvas.getContext = () => id === badCanvas ? null : context;
        elements[id] = canvas;
    }
    const media = { addEventListener: (_, listener) => { themeListener = listener; } };
    const sandbox = { Chart: library ? Chart : undefined, document: { documentElement: {}, getElementById: id => elements[id] },
        getComputedStyle: () => ({ getPropertyValue: name => colors[name.slice(2)] }), matchMedia: () => media };
    sandbox.window = sandbox;
    vm.runInNewContext(script, sandbox);
    return { elements, payload,
        dark() { colors = nightColors; themeListener(); },
        cleanup() { for (const id of ['daily-canvas', 'sender-canvas', 'hourly-canvas']) Chart.getChart(elements[id])?.destroy(); }
    };
}

test('bundled Chart.js draws line, doughnut and bar charts with the local counts', () => {
    const page = fixture();
    try {
        assert.equal(Chart.version, '4.5.1');
        assert.equal(page.elements['chart-fallback-notice'].hidden, true);
        for (const [id, type, length] of [['daily-canvas', 'line', 14], ['sender-canvas', 'doughnut', 3], ['hourly-canvas', 'bar', 24]]) {
            const canvas = page.elements[id];
            const chart = Chart.getChart(canvas);
            assert.equal(chart.config.type, type);
            assert.equal(chart.data.datasets[0].data.length, length);
            assert.ok(canvas.drawCalls > 0);
            assert.equal(canvas.parentElement.hidden, false);
            assert.equal(canvas.parentElement.parentElement.details.open, false);
        }
        const daily = Chart.getChart(page.elements['daily-canvas']);
        assert.equal(daily.data.datasets.length, 2);
        assert.equal(daily.getDatasetMeta(0)._parsed[13].y, 5);
        assert.equal(daily.getDatasetMeta(1)._parsed[13].y, 7);
        assert.equal(Chart.getChart(page.elements['hourly-canvas']).getDatasetMeta(0)._parsed[8].y, 13);
    } finally { page.cleanup(); }
});

test('a missing or blocked library leaves every summary and table visible', () => {
    const page = fixture({ library: false });
    assert.equal(page.elements['chart-fallback-notice'].hidden, false);
    for (const id of ['daily-canvas', 'sender-canvas', 'hourly-canvas']) {
        const frame = page.elements[id].parentElement;
        assert.equal(frame.hidden, true);
        assert.equal(frame.parentElement.details.open, true);
        assert.equal(frame.parentElement.classes.has('chart-ready'), false);
    }
});

test('one failed canvas keeps its summary while the other two charts still render', () => {
    const page = fixture({ badCanvas: 'daily-canvas' });
    try {
        assert.equal(page.elements['chart-fallback-notice'].hidden, false);
        assert.equal(page.elements['daily-canvas'].parentElement.hidden, true);
        assert.equal(page.elements['daily-canvas'].parentElement.parentElement.details.open, true);
        assert.ok(Chart.getChart(page.elements['sender-canvas']));
        assert.ok(Chart.getChart(page.elements['hourly-canvas']));
    } finally { page.cleanup(); }
});

test('system theme changes update all datasets and readable labels', () => {
    const page = fixture();
    try {
        page.dark();
        const daily = Chart.getChart(page.elements['daily-canvas']);
        assert.equal(daily.data.datasets[0].borderColor, nightColors.primary);
        assert.equal(daily.data.datasets[1].borderColor, nightColors.accent);
        assert.equal(Chart.getChart(page.elements['sender-canvas']).data.datasets[0].backgroundColor[2], nightColors.neutral);
        assert.equal(daily.options.color, nightColors.ink);
        assert.equal(Chart.getChart(page.elements['hourly-canvas']).options.scales.y.grid.color, nightColors.line);
    } finally { page.cleanup(); }
});

test('legacy totals and empty records keep unavailable charts as text without invented data', () => {
    const old = fixture({ data: { splitAvailable: false, selfDaily: Array(14).fill(null), otherDaily: Array(14).fill(null) } });
    try {
        assert.equal(Chart.getChart(old.elements['daily-canvas']), undefined);
        assert.equal(old.elements['daily-canvas'].parentElement.parentElement.details.open, true);
    } finally { old.cleanup(); }
    const empty = fixture({ data: { splitAvailable: false, days: [], selfDaily: [], otherDaily: [], share: [0, 0, 0], total: 0, timestamped: 0, hours: Array(24).fill(0) } });
    try {
        for (const id of ['daily-canvas', 'sender-canvas', 'hourly-canvas']) {
            assert.equal(Chart.getChart(empty.elements[id]), undefined);
            assert.equal(empty.elements[id].parentElement.hidden, true);
        }
        assert.equal(empty.elements['chart-fallback-notice'].hidden, true);
    } finally { empty.cleanup(); }
});
