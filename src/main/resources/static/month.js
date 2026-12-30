const messages = document.currentScript.dataset;

function comparisonValue(text, money = false) {
    const value = (money ? moneyNumber(text) : text.trim()).replace(/[  ]/g, " ").replace("−", "-").replace(",", ".");
    return /^[+-]?(?:\d+|\d{1,3}(?: \d{3})+)(?:\.\d+)?$/.test(value)
        ? value.replaceAll(" ", "").replace(/\.0+$/, "") : text;
}

function wholeRubles(text) {
    const value = comparisonValue(text, true);
    if (value.trim() === "") return 0;
    return /^[+-]?\d+$/.test(value) ? Number(value) : NaN;
}

function initMonthForm() {
    const main = document.querySelector("#month, #history");
    if (!main) return;
    const historyPercent = new Intl.NumberFormat(document.documentElement.lang, {style: "percent", maximumSignificantDigits: 5});
    const form = main.querySelector("#month-form, #history-form");
    const notice = main.querySelector("#unsaved");
    const yearLink = document.querySelector("[data-year-report]");
    const languagePicker = document.querySelector(".language-picker");
    if (languagePicker) languagePicker.onsubmit = null;
    if (!notice) {
        if (yearLink) yearLink.onclick = null;
        return;
    }
    const picker = main.querySelector("#period-picker");
    const dialog = main.querySelector("#unsaved-dialog");
    const error = main.querySelector("#request-error");
    // Thymeleaf can omit data-saved for an empty original amount.
    const fields = form.querySelectorAll(".actual-field input, [data-saved]");
    const shares = form.querySelectorAll("[data-history-share]");
    let continueNavigation;
    formatMoneyFields(form);

    function fieldValue(field, value = "") {
        return comparisonValue(value, field.matches(moneyFields));
    }

    function markChanges() {
        let dirty = false;
        for (const field of fields) {
            const changed = fieldValue(field, field.value) !== fieldValue(field, field.dataset.saved);
            field.classList.toggle("modified", changed);
            if (changed) dirty = true;
        }
        notice.hidden = !dirty;
        return dirty;
    }

    function clearError(input) {
        if (input.getAttribute("aria-invalid") !== "true") return;
        document.getElementById(input.getAttribute("aria-describedby"))?.remove();
        input.removeAttribute("aria-invalid");
        input.removeAttribute("aria-describedby");
    }

    for (const editor of form.querySelectorAll(".editor")) {
        const [amount, percent] = editor.querySelectorAll('input[type="text"]');
        const unit = editor.querySelector(".source-unit");
        let timer;
        let version = 0;
        editor.addEventListener("input", event => {
            const input = event.target;
            const other = input === amount ? percent : amount;
            unit.value = input === amount ? "amount" : "percent";
            clearError(other);
            if (percent.disabled) return;
            const request = ++version;
            clearTimeout(timer);
            if (fieldValue(input, input.value) === fieldValue(input, input.dataset.saved)) {
                const saved = other.dataset.saved ?? "";
                other.value = input === percent ? formatMoney(saved) : saved;
                unit.value = "amount";
                return;
            }
            other.value = "";
            if (!input.value) return;
            const body = new URLSearchParams({unit: unit.value, value: input.value,
                planningIncome: form.dataset.planningIncome, _csrf: form.elements._csrf.value});
            timer = setTimeout(async () => {
                try {
                    const response = await fetch(form.dataset.linkUrl, {method: "POST", body});
                    if (response.redirected || !response.ok) return;
                    const value = await response.text();
                    if (version === request && main.isConnected) {
                        other.value = input === percent ? formatMoney(value) : value;
                        markChanges();
                    }
                } catch {
                    // The source field stays editable. Save validates that field even if its preview failed.
                }
            }, 100);
        });
    }

    form.addEventListener("input", event => {
        clearError(event.target);
        markChanges();
        updateShares();
    });
    markChanges();
    updateShares();

    function updateShares() {
        if (shares.length === 0) return;
        const income = convertedField("income");
        for (const output of shares) {
            const amount = convertedField(output.dataset.historyShare);
            output.value = income && Number.isFinite(income) && Number.isFinite(amount)
                ? historyPercent.format(amount / income) : "—";
        }
    }

    function convertedField(key) {
        let rubles = wholeRubles(form.elements[key].value);
        for (const currency of ["RUB", "USD", "EUR"]) {
            const input = form.elements[key + "-" + currency];
            if (!input || !input.value.trim()) continue;
            const raw = input.value.trim().replace("−", "-").replace(",", ".");
            if (!/^-?\d+(?:\.\d{1,2})?$/.test(raw)) return NaN;
            const amount = Number(raw);
            if (amount === 0) continue;
            const unchanged = input.dataset.saved && Number(input.dataset.saved) === amount;
            const rate = unchanged ? input.dataset.savedRate : input.dataset.rate;
            if (!rate) return NaN;
            rubles += amount * Number(rate);
        }
        return Math.sign(rubles) * Math.round(Math.abs(rubles) * 100) / 100;
    }

    async function save(onSaved) {
        if (main.inert) return;
        const data = new URLSearchParams(new FormData(form));
        main.inert = true;
        error.hidden = true;
        try {
            const response = await fetch(form.action, {method: "POST", body: data});
            const page = new DOMParser().parseFromString(await response.text(), "text/html");
            const updated = page.getElementById(main.id);
            if (response.ok && updated?.querySelector("#save-success")) {
                if (languagePicker) {
                    const savedScreen = new URL(form.action);
                    languagePicker.elements.screen.value = savedScreen.pathname + savedScreen.search;
                }
                if (onSaved) {
                    onSaved();
                    return;
                }
                history.replaceState(history.state, "", form.action);
            } else if (!updated || (response.status !== 409 && response.status !== 422)) {
                error.textContent = response.status === 403 || page.getElementById("username")
                    ? messages.monthSessionEnded
                    : messages.monthSaveFailed;
                error.hidden = false;
                return;
            }
            main.replaceWith(updated);
            initMonthForm();
            updated.querySelector("#save-success, #save-conflict, [aria-invalid=true]")?.focus();
        } catch {
            error.textContent = messages.saveUnconfirmed;
            error.hidden = false;
        } finally {
            main.inert = false;
            if (!error.hidden) error.focus();
        }
    }

    form.addEventListener("submit", event => {
        event.preventDefault();
        save();
    });

    picker.addEventListener("submit", event => {
        if (event.defaultPrevented) return;
        const target = periodPickerDestination(picker);
        confirmNavigation(event, () => openPeriod(target));
    });

    main.addEventListener("finance:leave", event => confirmNavigation(event, event.detail));
    if (yearLink) yearLink.onclick = event => {
        if (event.button !== 0 || event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return;
        confirmNavigation(event, () => window.location.assign(yearLink.href));
    };

    if (languagePicker) {
        languagePicker.onsubmit = event => confirmNavigation(event, () => languagePicker.submit());
    }

    function confirmNavigation(event, navigate) {
        if (main.inert) {
            event.preventDefault();
            return;
        }
        if (!markChanges()) return;
        event.preventDefault();
        continueNavigation = navigate;
        dialog.returnValue = "stay";
        dialog.showModal();
    }

    dialog.addEventListener("click", event => {
        if (event.target === dialog) dialog.close("stay");
    });
    dialog.addEventListener("close", () => {
        picker.reset();
        if (dialog.returnValue === "discard") continueNavigation();
        if (dialog.returnValue === "save") save(continueNavigation);
    });
}

document.currentScript.addEventListener("finance:mount", initMonthForm);
initMonthForm();
