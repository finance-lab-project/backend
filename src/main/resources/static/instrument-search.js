document.querySelectorAll('[data-instrument-search]').forEach(picker => {
    const query = picker.querySelector('input');
    const searchButton = picker.querySelector('[data-search-button]');
    const status = picker.querySelector('[role="status"]');
    const results = picker.querySelector('ul');
    const instrument = picker.closest('form').elements.instrument;
    let pending;

    function clearResults() {
        pending?.abort();
        results.replaceChildren();
        status.textContent = '';
    }

    async function search() {
        clearResults();
        const term = query.value.trim();
        if (!term) {
            status.textContent = 'Введите тикер, ISIN или название.';
            return;
        }
        pending = new AbortController();
        const { signal } = pending;
        status.textContent = 'Поиск…';
        try {
            const url = new URL(picker.dataset.instrumentSearch, location.href);
            url.searchParams.set('q', term);
            const response = await fetch(url, { signal });
            if (!response.ok) throw new Error('Catalogue unavailable');
            const matches = await response.json();
            if (signal.aborted) return;
            status.textContent = matches.length ? 'Выберите инструмент.' : 'Инструменты не найдены.';
            for (const match of matches) {
                const item = document.createElement('li');
                const button = document.createElement('button');
                button.type = 'button';
                button.textContent = `${match.name} · ${match.type} · ${match.ticker} · ${match.isin}`;
                button.addEventListener('click', () => {
                    instrument.value = match.isin;
                    clearResults();
                    status.textContent = `Выбран инструмент ${match.name} · ${match.type} · ${match.isin}`;
                    instrument.focus();
                });
                item.append(button);
                results.append(item);
            }
        } catch {
            if (!signal.aborted) status.textContent = 'Каталог недоступен. Введите код инструмента вручную.';
        }
    }

    searchButton.addEventListener('click', search);
    query.addEventListener('input', clearResults);
    instrument.addEventListener('input', clearResults);
    query.addEventListener('keydown', event => {
        if (event.key === 'Enter' && !event.isComposing) {
            event.preventDefault();
            search();
        }
    });
    picker.hidden = false;
});
