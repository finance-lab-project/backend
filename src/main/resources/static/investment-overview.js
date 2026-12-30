async function loadInvestmentOverview() {
    const overview = document.querySelector('#ledger-overview');
    const status = document.querySelector('#overview-status');
    try {
        const response = await fetch(overview.dataset.url, { cache: 'no-store' });
        if (!response.ok || response.redirected) throw new Error('Overview request failed');
        overview.innerHTML = await response.text();
        status.textContent = '';
    } catch {
        status.textContent = status.dataset.failure;
    }
}

document.currentScript.addEventListener('finance:mount', loadInvestmentOverview);
if (document.getElementById('ledger-overview')) loadInvestmentOverview();
