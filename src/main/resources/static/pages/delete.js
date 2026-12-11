// "Usuń dom" from the website (docs/accounts-simplification.md §8). Without a fragment: the form that mails a link.
// With #token (from the mail): shows what would be deleted and deletes only on the button. The token never leaves the
// fragment except in the POST body; the page sets text only with textContent and shows prepared elements.
(function () {
    var parts = ['form', 'sent', 'ask', 'done', 'gone', 'failed', 'error', 'limited'];
    function show(id) {
        parts.forEach(function (other) {
            document.getElementById(other).classList.toggle('hidden', other !== id);
        });
    }
    function post(path, body) {
        return fetch(path, {method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(body)});
    }
    var token = location.hash.replace(/^#/, '');
    if (token === '') {
        show('form');
        var send = document.getElementById('send');
        document.getElementById('start').addEventListener('submit', function (event) {
            event.preventDefault();
            send.disabled = true;
            post('/v1/auth/deletion/start', {email: document.getElementById('email').value}).then(function (response) {
                send.disabled = false;
                if (response.status === 202 || response.status === 400 || response.status === 422) {
                    show('sent');
                } else if (response.status === 429) {
                    show('limited');
                } else {
                    show('error');
                    document.getElementById('form').classList.remove('hidden');
                }
            }, function () {
                send.disabled = false;
                show('error');
                document.getElementById('form').classList.remove('hidden');
            });
        });
        return;
    }
    if (!/^[A-Za-z0-9_-]{43}$/.test(token)) {
        show('failed');
        return;
    }
    post('/v1/auth/deletion/preview', {token: token}).then(function (response) {
        if (response.status === 403) {
            show('failed');
            return null;
        }
        if (!response.ok) {
            show(response.status === 429 ? 'limited' : 'error');
            return null;
        }
        return response.json();
    }, function () {
        show('error');
        return null;
    }).then(function (preview) {
        if (!preview) {
            return;
        }
        document.getElementById('name').textContent = '„' + preview.householdName + '”';
        document.getElementById('recipes').textContent = String(preview.recipes);
        document.getElementById('days').textContent = String(preview.restoreDays);
        show('ask');
    });
    var button = document.getElementById('delete');
    button.addEventListener('click', function () {
        button.disabled = true;
        post('/v1/auth/deletion/confirm', {token: token}).then(function (response) {
            if (response.status === 403) {
                show('failed');
                return null;
            }
            if (!response.ok) {
                button.disabled = false;
                show(response.status === 429 ? 'limited' : 'error');
                document.getElementById('ask').classList.remove('hidden');
                return null;
            }
            history.replaceState(null, '', location.pathname);
            return response.json();
        }, function () {
            button.disabled = false;
            show('error');
            document.getElementById('ask').classList.remove('hidden');
            return null;
        }).then(function (deleted) {
            if (!deleted) {
                return;
            }
            if (deleted.restorableUntil) {
                document.getElementById('until').textContent = new Date(deleted.restorableUntil)
                    .toLocaleDateString('pl-PL', {day: 'numeric', month: 'long', year: 'numeric'});
                show('done');
            } else {
                show('gone');
            }
        });
    });
})();
