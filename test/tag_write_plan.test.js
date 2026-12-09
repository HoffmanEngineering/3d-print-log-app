const assert = require('node:assert/strict');
const test = require('node:test');
const { findJavac, compile, runJava } = require('./helpers/javac');

const javac = findJavac();
let classesDir;

function ensureCompiled() {
    if (!classesDir) {
        classesDir = compile(['TagWritePlan.java']);
    }
    return classesDir;
}

/** TagWritePlan.main: "plan <page:hex>..." gives "ok <pages>" or "invalid". */
function plan(...entries) {
    return runJava(ensureCompiled(), 'TagWritePlan', ['plan', ...entries]);
}

/** "chip <GET_VERSION reply hex>" gives the last user page, or -1. */
function chip(versionHex) {
    return runJava(ensureCompiled(), 'TagWritePlan', ['chip', versionHex]);
}

/** "fits <last page> <page:hex>..." gives true or false. */
function fits(lastPage, ...entries) {
    return runJava(ensureCompiled(), 'TagWritePlan', ['fits', String(lastPage), ...entries]);
}

/** "matches <dump hex> <page:hex>..." gives true or false. */
function matches(dumpHex, ...entries) {
    return runJava(ensureCompiled(), 'TagWritePlan', ['matches', dumpHex, ...entries]);
}

const skip = javac ? false : 'no javac (CI installs a JDK with setup-java)';

test('a plan of user pages with 8 hex digits each is accepted, in ascending order', { skip }, () => {
    assert.equal(plan('5:00000000', '4:7B006500'), 'ok 4,5');
});

test('pages 0-3 are never written: UID, lock bytes and capability container', { skip }, () => {
    assert.equal(plan('3:E1101200'), 'invalid');
    assert.equal(plan('2:00000000'), 'invalid');
    assert.equal(plan('0:00000000'), 'invalid');
});

test('pages past the largest NTAG user area are refused', { skip }, () => {
    assert.equal(plan('225:00000000'), 'ok 225');
    assert.equal(plan('226:00000000'), 'invalid');
});

test('malformed data, a repeated page and an empty plan are refused', { skip }, () => {
    assert.equal(plan('4:7B0065'), 'invalid');
    assert.equal(plan('4:7b006500'), 'invalid');
    assert.equal(plan('4:7B00650G'), 'invalid');
    assert.equal(plan('4:00000000', '4:11111111'), 'invalid');
    assert.equal(plan(), 'invalid');
});

test('a plan longer than any NTAG user area is refused', { skip }, () => {
    const pages = [];
    for (let p = 4; p <= 226; p++) {
        pages.push(`${p}:00000000`);
    }
    assert.equal(plan(...pages), 'invalid');
});

test('GET_VERSION names the NTAG and its last user page', { skip }, () => {
    assert.equal(chip('0004040201000F03'), '39'); // NTAG213
    assert.equal(chip('0004040201001103'), '129'); // NTAG215
    assert.equal(chip('0004040201001303'), '225'); // NTAG216
});

test('anything but an NXP NTAG213/215/216 is not written', { skip }, () => {
    assert.equal(chip('0004030101000B03'), '-1'); // Ultralight EV1
    assert.equal(chip('0005040201000F03'), '-1'); // another vendor
    assert.equal(chip('0004040201000E03'), '-1'); // NTAG210-class size
    assert.equal(chip('000404'), '-1');
    assert.equal(chip(''), '-1');
});

test('a plan fits only when every page is within the chip', { skip }, () => {
    assert.equal(fits(39, '4:00000000', '39:00000000'), 'true');
    assert.equal(fits(39, '4:00000000', '40:00000000'), 'false');
    assert.equal(fits(-1, '4:00000000'), 'false');
});

test('a read-back matches only when every written page holds what was written', { skip }, () => {
    const dump = '00'.repeat(16) + '7B006500' + 'AABBCCDD';
    assert.equal(matches(dump, '4:7B006500', '5:AABBCCDD'), 'true');
    assert.equal(matches(dump, '4:7B006500', '5:AABBCCDE'), 'false');
    // A dump that stops before a written page cannot confirm it.
    assert.equal(matches(dump, '6:00000000'), 'false');
});
