(() => {
    const panel = document.querySelector('#market-valuations');
    const button = panel.querySelector('[data-refresh]');
    const refreshForm = panel.querySelector('[data-refresh-form]');
    const interval = panel.querySelector('[data-interval]');
    const status = panel.querySelector('[role="status"]');
    const positions = panel.querySelector('[data-positions]');
    const manualRefresh = panel.querySelector('[data-manual-refresh]');
    const lastRefresh = manualRefresh.querySelector('time');
    const successfulSource = manualRefresh.querySelector('[data-successful-source]');
    const noSuccess = manualRefresh.querySelector('[data-no-success]');
    const preference = 'valuation-interval:' + panel.dataset.url;
    const moscowClock = new Intl.DateTimeFormat('ru-RU', {
        timeZone: 'Europe/Moscow', year: 'numeric', month: '2-digit', day: '2-digit',
        hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23',
    });
    const dayMs = 86400000;
    let timer;
    let midnightTimer;
    let savedQuotes = JSON.parse(panel.dataset.quotes);
    let quotes = savedQuotes;
    let refreshing = false;

    function render(position, today) {
        const item = document.createElement('li');
        const holding = position.instrument + ' · Количество: ' + position.units;
        if (!position.tradeDate) {
            item.textContent = holding + ' · Нет котировки';
            return item;
        }
        const age = today === null ? position.ageDays : (today - Date.parse(position.tradeDate)) / dayMs;
        const details = [
            holding,
            position.source,
            'Режим торгов: ' + position.board,
            'Котировка: ' + position.price + ' ' + position.quoteUnit,
            'Валюта: ' + position.currency,
            'Дата торгов: ' + position.tradeDate,
            'Возраст (дней): ' + age,
        ];
        if (today !== null && age > 7) details.push('Котировка устарела');
        if (position.nominal !== null) {
            details.push('Номинал: ' + position.nominal + ' ' + position.currency,
                'НКД за единицу: ' + (position.accrued === null ? 'нет данных' : position.accrued + ' ' + position.currency),
                'Оценка без НКД: ' + position.cleanValue + ' ' + position.currency);
        }
        details.push('Оценка: ' + (position.value === null ? 'нет данных' : position.value + ' ' + position.currency));
        item.textContent = details.join(' · ');
        return item;
    }

    function renderQuotes(nextQuotes = quotes) {
        clearTimeout(midnightTimer);
        let today = null;
        if (Number(interval.value) > 0) {
            const now = new Date();
            const parts = Object.fromEntries(moscowClock.formatToParts(now).map(part => [part.type, part.value]));
            today = Date.UTC(parts.year, parts.month - 1, parts.day);
            const elapsed = ((Number(parts.hour) * 60 + Number(parts.minute)) * 60 + Number(parts.second))
                * 1000 + now.getUTCMilliseconds();
            midnightTimer = setTimeout(renderQuotes, dayMs - elapsed);
        }
        positions.replaceChildren(...nextQuotes.map(position => render(position, today)));
        quotes = nextQuotes;
    }

    function showSuccess(time, data) {
        lastRefresh.dateTime = time;
        lastRefresh.textContent = moscowClock.format(new Date(time)) + ' (МСК)';
        noSuccess.hidden = true;
        successfulSource.textContent = [...new Set(data.filter(position => position.tradeDate)
            .map(position => position.source + ' · Дата торгов: ' + position.tradeDate))].join('; ');
    }

    function showFailure() {
        status.textContent = positions.childElementCount
            ? 'Не удалось обновить котировки. Показаны последние полученные данные.'
            : 'Не удалось получить котировки. Повторите обновление.';
    }

    function schedule() {
        clearTimeout(timer);
        if (!refreshing && Number(interval.value) > 0) {
            timer = setTimeout(refresh, Number(interval.value) * 60000);
        }
    }

    async function refresh(byButton = false) {
        if (refreshing) return;
        clearTimeout(timer);
        refreshing = true;
        button.disabled = true;
        status.textContent = 'Обновление котировок…';
        try {
            const response = await fetch(panel.dataset.url, {
                method: byButton ? 'POST' : 'GET',
                body: byButton ? new URLSearchParams(new FormData(refreshForm)) : undefined,
                cache: 'no-store',
                headers: { Accept: 'application/json' },
            });
            if (!response.ok) throw new Error('Quote request failed');
            const data = await response.json();
            if (!Array.isArray(data)) throw new Error('Invalid quote response');
            const dated = data.filter(position => position.tradeDate);
            if (byButton && dated.length) {
                const time = response.headers.get('X-Quote-Refreshed-At');
                if (!time) throw new Error('Missing refresh time');
                showSuccess(time, data);
                savedQuotes = data;
            }
            renderQuotes(data);
            status.textContent = quotes.length ? 'Котировки проверены.' : 'Открытых позиций нет.';
        } catch {
            if (byButton && Number(interval.value) === 0 && savedQuotes.length) renderQuotes(savedQuotes);
            else renderQuotes();
            showFailure();
        } finally {
            refreshing = false;
            button.disabled = false;
            schedule();
        }
    }

    try {
        const saved = sessionStorage.getItem(preference);
        if (Array.from(interval.options).some(option => option.value === saved)) interval.value = saved;
    } catch {
        // Refresh still works when browser storage is unavailable.
    }
    interval.addEventListener('change', () => {
        try {
            sessionStorage.setItem(preference, interval.value);
        } catch {
            // The selection remains active on this page.
        }
        manualRefresh.hidden = Number(interval.value) > 0;
        renderQuotes();
        schedule();
    });
    manualRefresh.hidden = Number(interval.value) > 0;
    refreshForm.addEventListener('submit', event => {
        event.preventDefault();
        refresh(true);
    });
    renderQuotes();
    if (panel.dataset.succeededAt) showSuccess(panel.dataset.succeededAt, savedQuotes);
    if (Number(interval.value) === 0 && panel.dataset.failed === 'true') showFailure();
    else refresh();
})();
