const moneyFields = "input[data-money]";
const moneySuffix = "\u00a0₽";
const moneySpaces = /[ \u00a0\u202f]/g;
const moneyPattern = /^[+−-]?(?:\d+|\d{1,3}(?:[ \u00a0\u202f]\d{3})+)(?:[,.]\d*)?$/;

function moneyNumber(value) {
    return value.trim().replace(/[ \u00a0\u202f]*₽$/, "");
}

function formatMoney(value) {
    const number = moneyNumber(value);
    if (!number && !value.includes("₽")) return "";
    if (!moneyPattern.test(number)) return value;
    const [whole, fraction] = number.replace(moneySpaces, "").replace("-", "−").split(/[,.]/);
    const grouped = whole.replace(/\B(?=(\d{3})+(?!\d))/g, "\u00a0");
    return grouped + (fraction === undefined ? "" : "," + fraction) + moneySuffix;
}

const lastMoneyValues = new WeakMap();

function formatMoneyFields(root) {
    for (const input of root.querySelectorAll(moneyFields)) {
        const formatted = formatMoney(input.value);
        if (formatted !== input.value) input.value = formatted;
        lastMoneyValues.set(input, input.value);
    }
}

function moneyCaret(value, offset) {
    let position = 0;
    while (offset > 0 && position < value.length) {
        if (value[position] !== "\u00a0") offset--;
        position++;
    }
    return position;
}

const moneyEdits = new WeakMap();

function rememberMoneySelection(event) {
    const input = event.target;
    if (!input.matches(moneyFields) || event.isComposing) return;
    moneyEdits.set(input, {value: input.value, start: input.selectionStart, end: input.selectionEnd});
}

document.addEventListener("beforeinput", rememberMoneySelection, true);
document.addEventListener("paste", rememberMoneySelection, true);

document.addEventListener("input", event => {
    const input = event.target;
    if (!input.matches(moneyFields) || event.isComposing) return;
    let previous = moneyEdits.get(input);
    moneyEdits.delete(input);
    const last = lastMoneyValues.get(input);
    if (!previous && event.inputType === "insertFromPaste" && last !== undefined) {
        // Some mobile editors emit only input. The suffix after the caret was untouched.
        const caret = input.selectionStart;
        const tail = input.value.slice(caret);
        if (last.endsWith(tail)) {
            const end = last.length - tail.length;
            let start = 0;
            while (start < end && start < caret && last[start] === input.value[start]) start++;
            previous = {value: last, start, end};
        }
    }
    formatMoneyEdit(input, event.inputType, previous, last);
    lastMoneyValues.set(input, input.value);
}, true);

function formatMoneyEdit(input, inputType, previous, last) {
    let value = input.value;
    let caret = input.selectionStart;
    if (!previous && inputType === "deleteContentBackward" && caret === value.length
            && value.endsWith("\u00a0") && moneyPattern.test(value.slice(0, -1))) {
        // The browser removed the currency symbol without sending beforeinput.
        previous = {value: value + "₽", start: caret + 1, end: caret + 1};
    }
    if (previous?.value.endsWith(moneySuffix) && moneyPattern.test(moneyNumber(previous.value))
            && inputType !== "historyUndo" && inputType !== "historyRedo") {
        const pasted = inputType === "insertFromPaste" ? value.slice(previous.start, caret) : null;
        const pastedNumber = pasted === null ? null : moneyNumber(pasted);
        if (pastedNumber !== null && !moneyPattern.test(pastedNumber)) return;
        const end = previous.value.length - moneySuffix.length;
        const collapsed = previous.start === previous.end;
        const backward = collapsed && inputType === "deleteContentBackward";
        const forward = collapsed && inputType === "deleteContentForward";
        if (backward && (previous.start > end || previous.value[previous.start - 1] === "\u00a0")) {
            const digit = previous.start > end ? end - 1 : previous.start - 2;
            value = previous.value.slice(0, digit) + previous.value.slice(digit + 1, end);
            caret = digit;
        } else if (forward && previous.start < end && previous.value[previous.start] === "\u00a0") {
            value = previous.value.slice(0, previous.start) + previous.value.slice(previous.start + 2, end);
            caret = previous.start;
        } else {
            // Strip the surviving part of the old suffix, including when typing after it.
            const prefix = previous.value.slice(end, Math.max(end, previous.start));
            const suffix = previous.value.slice(Math.max(end, previous.end));
            const left = backward ? prefix.slice(0, -1) : prefix;
            const right = forward && previous.end >= end ? suffix.slice(1) : suffix;
            if (right && value.endsWith(right)) value = value.slice(0, -right.length);
            if (left && value.slice(end, end + left.length) === left) {
                value = value.slice(0, end) + value.slice(end + left.length);
                caret -= left.length;
            }
        }
        if (pasted !== null) {
            const start = caret - pasted.length;
            value = value.slice(0, start) + pastedNumber + value.slice(caret);
            caret = start + pastedNumber.length;
        }
        // Native edits can split or leave behind a grouping separator.
        if ((previous.start !== 0 || previous.end < end) && /^[+−-]?[\d \u00a0\u202f]*([,.]\d*)?$/.test(value)) {
            caret = value.slice(0, caret).replace(moneySpaces, "").length;
            value = value.replace(moneySpaces, "");
        }
    } else if (!previous && last !== undefined && moneyPattern.test(moneyNumber(last)) && value.endsWith(moneySuffix)
            && /^(insertText|deleteContentBackward|deleteContentForward)$/.test(inputType)) {
        // Some editors only report the resulting value, with the old grouping and suffix intact.
        const number = value.slice(0, -moneySuffix.length);
        if (/^[+−-]?[\d \u00a0\u202f]*([,.]\d*)?$/.test(number)) {
            caret = number.slice(0, caret).replace(moneySpaces, "").length;
            value = number.replace(moneySpaces, "");
        }
    }
    const formatted = formatMoney(value);
    if (formatted === input.value) return;
    input.value = formatted;
    const position = formatted.endsWith(moneySuffix) && formatted !== value
        ? moneyCaret(moneyNumber(formatted), moneyNumber(value.slice(0, caret)).replace(moneySpaces, "").length)
        : caret;
    input.setSelectionRange(position, position);
}

document.currentScript?.addEventListener("finance:mount", () => formatMoneyFields(document));
formatMoneyFields(document);
