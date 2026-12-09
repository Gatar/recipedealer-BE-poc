// The pairing code comes in the fragment (never sent to the server). Checked against the code alphabet and put into
// the page with textContent only (docs/accounts-simplification.md §5, XSS).
(function () {
    var code = decodeURIComponent(location.hash.replace(/^#/, '')).toUpperCase().replace(/[\s-]/g, '');
    var valid = /^[ABCDEFGHJKMNPQRSTUVWXYZ23456789]{10}$/.test(code);
    if (valid) {
        document.getElementById('code').textContent = code.slice(0, 5) + '-' + code.slice(5);
    }
    document.getElementById(valid ? 'valid' : 'invalid').classList.remove('hidden');
})();
