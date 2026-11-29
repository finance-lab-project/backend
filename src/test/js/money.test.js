const assert = require("node:assert/strict");
const fs = require("node:fs");
const vm = require("node:vm");
const test = require("node:test");

function editor(initial = "") {
    const handlers = {};
    const input = {
        value: initial,
        matches: () => true,
        setSelectionRange(start, end) {
            this.selectionStart = start;
            this.selectionEnd = end;
        }
    };
    const document = {
        querySelectorAll: () => [input],
        addEventListener: (type, handler) => { handlers[type] = handler; }
    };
    vm.runInNewContext(fs.readFileSync("src/main/resources/static/money.js", "utf8"), {document});
    const edit = (start, end, text, inputType, withBeforeInput = true) => {
        input.setSelectionRange(start, end);
        const event = {target: input, inputType};
        if (withBeforeInput) handlers.beforeinput(event);
        if (start === end && inputType === "deleteContentBackward") start--;
        if (start === end && inputType === "deleteContentForward") end++;
        input.value = input.value.slice(0, start) + text + input.value.slice(end);
        input.setSelectionRange(start + text.length, start + text.length);
        handlers.input(event);
    };
    return {input, edit};
}

test("typing and pasting group rubles and leave the caret before the currency", () => {
    const {input, edit} = editor();
    for (const digit of "30000") edit(input.selectionStart ?? 0, input.selectionStart ?? 0, digit, "insertText");
    assert.equal(input.value, "30\u00a0000\u00a0₽");
    assert.equal(input.selectionStart, 6);
    edit(0, input.value.length, "30\u202f000 ₽", "insertFromPaste");
    assert.equal(input.value, "30\u00a0000\u00a0₽");
});

test("middle insertion and deletion keep the caret next to the edited digits", () => {
    const {input, edit} = editor("30 000");
    edit(1, 1, "1", "insertText");
    assert.equal(input.value, "310\u00a0000\u00a0₽");
    assert.equal(input.selectionStart, 2);
    edit(4, 4, "", "deleteContentBackward");
    assert.equal(input.value, "31\u00a0000\u00a0₽");
    assert.equal(input.selectionStart, 2);
});

test("raw paste into an empty field formats the amount", () => {
    const {input, edit} = editor();
    edit(0, 0, "30000", "insertFromPaste");
    assert.equal(input.value, "30\u00a0000\u00a0₽");
    assert.equal(input.selectionStart, 6);
});

test("partial paste preserves malformed grouping for validation", () => {
    const {input, edit} = editor("1000");
    edit(5, 5, "3 00", "insertFromPaste");
    assert.equal(input.value, "1\u00a00003 00\u00a0₽");
    assert.equal(input.selectionStart, 9);
});

test("formatted paste in the middle strips the pasted currency and keeps the caret after the inserted digits", () => {
    const {input, edit} = editor("1234");
    edit(1, 1, "30 000 ₽", "insertFromPaste");
    assert.equal(input.value, "130\u00a0000\u00a0234\u00a0₽");
    assert.equal(input.selectionStart, 7);
});

test("backspace can clear explicit zero, including from the end of the suffix", () => {
    const {input, edit} = editor();
    assert.equal(input.value, "");
    edit(0, 0, "0", "insertText");
    assert.equal(input.value, "0\u00a0₽");
    edit(input.value.length, input.value.length, "", "deleteContentBackward");
    assert.equal(input.value, "");
    assert.equal(input.selectionStart, 0);
});

test("money formatting retains fractional digits and invalid input for validation", () => {
    const {input, edit} = editor();
    edit(0, 0, "-30000.01", "insertFromPaste");
    assert.equal(input.value, "−30\u00a0000,01\u00a0₽");
    edit(0, input.value.length, "3 00", "insertFromPaste");
    assert.equal(input.value, "3 00");
});

test("backspace without beforeinput clears zero and resets the caret", () => {
    const {input, edit} = editor("0");
    edit(input.value.length, input.value.length, "", "deleteContentBackward", false);
    assert.equal(input.value, "");
    assert.equal(input.selectionStart, 0);
});

test("middle insertion without beforeinput regroups and keeps the caret after the inserted digit", () => {
    const {input, edit} = editor("30000");
    edit(2, 2, "1", "insertText", false);
    assert.equal(input.value, "301\u00a0000\u00a0₽");
    assert.equal(input.selectionStart, 3);
});

test("deleting the selected zero without beforeinput clears the field", () => {
    const {input, edit} = editor("0");
    edit(0, 1, "", "deleteContentBackward", false);
    assert.equal(input.value, "");
    assert.equal(input.selectionStart, 0);
});

test("paste without beforeinput regroups a middle insertion and preserves the caret", () => {
    const {input, edit} = editor("30000");
    edit(1, 1, "30000", "insertFromPaste", false);
    assert.equal(input.value, "3\u00a0300\u00a0000\u00a0000\u00a0₽");
    assert.equal(input.selectionStart, 8);
});

test("editing a malformed paste keeps the user's invalid separators for validation", () => {
    for (const before of [true, false]) {
        const {input, edit} = editor("1000");
        edit(5, 5, "3 00", "insertFromPaste", before);
        edit(1, 1, "2", "insertText", before);
        assert.equal(input.value, "12\u00a00003 00\u00a0₽");
        assert.equal(input.selectionStart, 2);
    }
});
