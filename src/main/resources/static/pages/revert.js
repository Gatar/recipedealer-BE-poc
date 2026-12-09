// The revert token comes in the fragment (never in a server log). Checked against its alphabet before use; the page
// changes text only by showing prepared elements (docs/accounts-simplification.md §5, XSS).
(function () {
    var token = location.hash.replace(/^#/, '');
    function show(id) {
        ['ask', 'done', 'failed', 'error'].forEach(function (other) {
            document.getElementById(other).classList.toggle('hidden', other !== id);
        });
    }
    if (!/^[A-Za-z0-9_-]{43}$/.test(token)) {
        show('failed');
        return;
    }
    show('ask');
    var button = document.getElementById('revert');
    button.addEventListener('click', function () {
        button.disabled = true;
        fetch('/v1/auth/identity-change/revert', {
            method: 'POST',
            headers: {'Content-Type': 'application/json'},
            body: JSON.stringify({token: token})
        }).then(function (response) {
            if (response.ok) {
                history.replaceState(null, '', location.pathname);
                show('done');
            } else if (response.status === 403) {
                show('failed');
            } else {
                button.disabled = false;
                show('error');
                document.getElementById('ask').classList.remove('hidden');
            }
        }, function () {
            button.disabled = false;
            show('error');
            document.getElementById('ask').classList.remove('hidden');
        });
    });
})();
