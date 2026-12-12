(function () {
	'use strict';
	var base = location.pathname.replace(/[^/]*$/, '');
	var $ = function (id) { return document.getElementById(id); };
	var csrf = null;
	var folders = [], folder = 'INBOX', page = 0, query = '', total = 0, pageSize = 50;
	var current = null;      // the message that is open: the server's JSON for it
	var showing = 'html';    // what the reader shows when a message has both
	var compose = null;      // the message being written: { uploads: [], replyTo, references, draftUid }
	var refresher = null;

	// ---------------------------------------------------------------- look and feel
	// (the page still works, in its own colours, if the look's files are not there)
	var look = typeof ParleyLook === 'undefined' ? { init: function () { return Promise.resolve(); }, button: function () { return document.createTextNode(''); } } : ParleyLook;
	look.init({
		settings: [
			{ key: 'fontSize', label: 'Text size', type: 'number', min: 10, max: 28, step: 1, default: 14,
				apply: function (value) { document.documentElement.style.setProperty('--mail-font', value + 'px'); } },
			{ key: 'density', label: 'Message list', type: 'choice', default: 'comfortable',
				options: [{ value: 'comfortable', label: 'Comfortable' }, { value: 'compact', label: 'Compact' }],
				apply: function (value) { document.body.classList.toggle('compact', value === 'compact'); } },
			{ key: 'messageFont', label: 'Message text', type: 'choice', default: 'page',
				options: [{ value: 'page', label: 'Same font as the page' }, { value: 'fixed', label: 'Fixed-width font' }],
				apply: function (value) { document.body.classList.toggle('fixed-text', value === 'fixed'); } }
		]
	}).then(function () {
		if (typeof ParleyLook !== 'undefined') {
			$('lookMenu').hidden = false;
			$('lookMenu').addEventListener('click', function () { ParleyLook.open(); });
		}
	});

	// ---------------------------------------------------------------- talking to the server
	function api(path, options) {
		options = options || {};
		options.headers = Object.assign({ 'X-Mail-Web': '1' }, options.headers || {});
		options.credentials = 'same-origin';
		return fetch(base + 'api/' + path, options);
	}

	function getJson(path) {
		return api(path).then(read);
	}

	function postJson(path, body) {
		return api(path, { method: 'POST', headers: { 'Content-Type': 'application/json', 'X-Mail-Csrf': csrf || '' }, body: JSON.stringify(body || {}) }).then(read);
	}

	function read(resp) {
		if (resp.status === 401) { show({ loggedIn: false }); throw new Error('Your session has ended: log in again'); }
		return resp.json().catch(function () { return {}; }).then(function (data) {
			if (!resp.ok) { throw new Error(data.error || 'The server said ' + resp.status); }
			return data;
		});
	}

	function say(text, isError) {
		var s = $('status');
		s.textContent = text || '';
		s.className = isError ? 'error' : '';
	}

	function failed(e) { say(e.message || String(e), true); }

	// ---------------------------------------------------------------- login
	function show(session) {
		var loggedIn = session && session.loggedIn;
		$('login').hidden = loggedIn;
		$('app').hidden = !loggedIn;
		if (loggedIn) {
			csrf = session.csrf;
			$('who').textContent = session.user;
			$('filesMenu').hidden = !session.files;
			startApp();
		} else {
			csrf = null;
			stopRefresh();
			current = null;
			$('password').value = '';
			$('name').focus();
		}
	}

	$('login').addEventListener('submit', function (ev) {
		ev.preventDefault();
		$('error').textContent = '';
		var form = new URLSearchParams();
		form.set('name', $('name').value.trim());
		form.set('password', $('password').value);
		api('login', { method: 'POST', headers: { 'Content-Type': 'application/x-www-form-urlencoded' }, body: form.toString() })
			.then(function (resp) {
				return resp.json().catch(function () { return {}; }).then(function (data) {
					if (!resp.ok) { $('error').textContent = data.error || 'Login failed'; return; }
					show(data);
				});
			}).catch(function () { $('error').textContent = 'The server can not be reached'; });
	});

	$('logout').addEventListener('click', function () {
		api('logout', { method: 'POST', headers: { 'X-Mail-Csrf': csrf || '' } }).then(function () { show({ loggedIn: false }); });
	});

	// ---------------------------------------------------------------- folders
	function startApp() {
		folder = 'INBOX'; page = 0; query = ''; $('search').value = '';
		panes('list');
		loadFolders().then(function () { loadMessages(); }).catch(failed);
		stopRefresh();
		refresher = setInterval(function () { loadFolders().catch(function () {}); if (page === 0 && !query) { loadMessages(true); } }, 60000);
	}

	function stopRefresh() { if (refresher) { clearInterval(refresher); refresher = null; } }

	function loadFolders() {
		return getJson('mail/folders').then(function (data) {
			folders = data.folders.filter(function (f) { return f.selectable; });
			renderFolders();
			fillSelect($('moveTo'), true);
		});
	}

	function folderLabel(f) {
		return f.inbox ? 'Inbox' : f.use ? f.use.charAt(0).toUpperCase() + f.use.slice(1) : f.shortName || f.name;
	}

	function renderFolders() {
		var ul = $('folderList');
		ul.textContent = '';
		folders.slice().sort(function (a, b) { return rank(a) - rank(b) || a.name.localeCompare(b.name); }).forEach(function (f) {
			var li = document.createElement('li');
			if (f.delimiter && f.name.indexOf(f.delimiter) > 0) { li.className = 'sub'; }
			if (f.name === folder) { li.className += ' current'; }
			var name = document.createElement('span');
			name.textContent = folderLabel(f);
			li.appendChild(name);
			if (f.unseen) {
				var c = document.createElement('span');
				c.className = 'count';
				c.textContent = f.unseen;
				li.appendChild(c);
			}
			li.addEventListener('click', function () { openFolder(f.name); });
			ul.appendChild(li);
		});
	}

	function rank(f) { return f.inbox ? 0 : { drafts: 1, sent: 2, archive: 3, junk: 4, trash: 5 }[f.use] || 9; }

	function fillSelect(sel, withHint) {
		sel.textContent = '';
		if (withHint) { var h = document.createElement('option'); h.value = ''; h.textContent = 'Move to…'; sel.appendChild(h); }
		folders.forEach(function (f) {
			var o = document.createElement('option');
			o.value = f.name;
			o.textContent = folderLabel(f);
			sel.appendChild(o);
		});
	}

	function openFolder(name) {
		folder = name; page = 0; query = ''; $('search').value = ''; current = null;
		showReader(false);
		renderFolders();
		panes('list');
		loadMessages();
	}

	// ---------------------------------------------------------------- the message list
	function loadMessages(quiet) {
		var f = folder, p = page, q = query;
		return getJson('mail/messages?folder=' + encodeURIComponent(f) + '&page=' + p + (q ? '&q=' + encodeURIComponent(q) : '')).then(function (data) {
			if (f !== folder || p !== page || q !== query) { return; }
			total = data.total; pageSize = data.pageSize;
			renderList(data.messages);
			if (!quiet) { say(''); }
		}).catch(function (e) { if (!quiet) { failed(e); } });
	}

	function formatDate(iso) {
		if (!iso) { return ''; }
		var d = new Date(iso), now = new Date();
		return d.toDateString() === now.toDateString() ? d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' }) : d.toLocaleDateString([], { year: 'numeric', month: 'short', day: 'numeric' });
	}

	function renderList(messages) {
		var ul = $('messageList');
		ul.textContent = '';
		messages.forEach(function (m) {
			var li = document.createElement('li');
			li.className = (m.seen ? '' : 'unread') + (current && current.uid === m.uid ? ' current' : '');
			li.dataset.uid = m.uid;
			var from = document.createElement('span'); from.className = 'from'; from.textContent = m.from || '(no sender)';
			var date = document.createElement('span'); date.className = 'date'; date.textContent = (m.attachments ? '📎 ' : '') + (m.flagged ? '⚑ ' : '') + formatDate(m.date);
			var subj = document.createElement('span'); subj.className = 'subj'; subj.textContent = m.subject || '(no subject)';
			li.appendChild(from); li.appendChild(date); li.appendChild(subj);
			li.addEventListener('click', function () { openMessage(m.uid); });
			ul.appendChild(li);
		});
		var from1 = total === 0 ? 0 : page * pageSize + 1;
		$('range').textContent = total === 0 ? (query ? 'No match' : 'Empty') : from1 + '–' + Math.min(total, (page + 1) * pageSize) + ' of ' + total;
		$('prev').disabled = page === 0;
		$('next').disabled = (page + 1) * pageSize >= total;
	}

	$('prev').addEventListener('click', function () { if (page > 0) { page--; loadMessages(); } });
	$('next').addEventListener('click', function () { if ((page + 1) * pageSize < total) { page++; loadMessages(); } });
	$('searchForm').addEventListener('submit', function (ev) { ev.preventDefault(); query = $('search').value.trim(); page = 0; panes('list'); loadMessages(); });

	// ---------------------------------------------------------------- reading
	function names(list) {
		return (list || []).map(function (a) { return a.name ? a.name + ' <' + a.address + '>' : a.address; }).join(', ');
	}

	function header(dl, label, value) {
		if (!value) { return; }
		var dt = document.createElement('dt'); dt.textContent = label;
		var dd = document.createElement('dd'); dd.textContent = value;
		dl.appendChild(dt); dl.appendChild(dd);
	}

	function showReader(on) {
		$('empty').hidden = on;
		$('message').hidden = !on;
		if (!on) { $('html').removeAttribute('src'); }
	}

	function openMessage(uid) {
		return getJson('mail/message?folder=' + encodeURIComponent(folder) + '&uid=' + uid).then(function (m) {
			current = m;
			showReader(true);
			$('subject').textContent = m.subject || '(no subject)';
			var dl = $('headers');
			dl.textContent = '';
			header(dl, 'From', names(m.from));
			header(dl, 'To', names(m.to));
			header(dl, 'Cc', names(m.cc));
			header(dl, 'Date', m.date ? new Date(m.date).toLocaleString() : '');
			var atts = $('attachments');
			atts.textContent = '';
			(m.attachmentList || []).forEach(function (a) {
				var li = document.createElement('li');
				var link = document.createElement('a');
				link.href = base + 'api/mail/part?folder=' + encodeURIComponent(folder) + '&uid=' + m.uid + '&part=' + encodeURIComponent(a.part);
				link.textContent = a.name + ' (' + size(a.size) + ')';
				li.appendChild(link);
				atts.appendChild(li);
			});
			$('flag').textContent = m.flagged ? 'Unflag' : 'Flag';
			var isDraft = folderUse(folder) === 'drafts';
			$('editDraft').hidden = !isDraft;
			showing = m.hasHtml ? 'html' : 'text';
			renderBody(false);
			panes('reader');
			markSeen(uid);
		}).catch(failed);
	}

	function folderUse(name) {
		var f = folders.filter(function (x) { return x.name === name; })[0];
		return f ? f.use : null;
	}

	// Plain text is shown as text (never as markup); web addresses and e-mail addresses become links, and
	// quoted lines (starting with >) are marked, deeper replies more strongly, and the signature after a -- line is dimmed.
	var LINK = /(https?:\/\/[^\s<>"]+|www\.[^\s<>"]+|[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,})/g;
	function renderText(el, text) {
		el.textContent = '';
		var inSignature = false;
		String(text).split('\n').forEach(function (line, i, lines) {
			var row = document.createElement('span');
			var quoted = /^(\s*>)+/.exec(line);
			if (quoted) {
				var depth = quoted[0].split('>').length - 1;       // > is one level, > > or >> two, ...
				row.className = 'quote q' + Math.min(depth, 4);
			} else if (inSignature || /^-- ?$/.test(line)) {
				inSignature = true;                                  // after a "-- " line the rest is the signature
				row.className = 'sig';
			}
			var last = 0, mt;
			LINK.lastIndex = 0;
			while ((mt = LINK.exec(line)) !== null) {
				var url = mt[0], trail = '';
				var cut = /[.,;:!?)\]'"]+$/.exec(url);       // punctuation that ends the sentence, not the address
				if (cut) { trail = cut[0]; url = url.slice(0, url.length - trail.length); }
				if (!url) { continue; }
				row.appendChild(document.createTextNode(line.slice(last, mt.index)));
				var a = document.createElement('a');
				a.textContent = url;
				a.href = url.indexOf('@') > 0 && !/^(https?:|www\.)/i.test(url) ? 'mailto:' + url : (/^www\./i.test(url) ? 'https://' + url : url);
				a.target = '_blank';
				a.rel = 'noopener noreferrer';
				row.appendChild(a);
				last = mt.index + url.length;
				LINK.lastIndex = last;
			}
			row.appendChild(document.createTextNode(line.slice(last) + (i < lines.length - 1 ? '\n' : '')));
			el.appendChild(row);
		});
	}

	// the pictures attached to the message are shown under its text (the server sends only png, jpeg, gif and webp as images)
	function renderImages(el, attachments) {
		el.textContent = '';
		attachments.forEach(function (a) {
			if (!/^image\/(png|jpeg|gif|webp)$/i.test(a.type || '')) { return; }
			var img = document.createElement('img');
			img.src = base + 'api/mail/part?folder=' + encodeURIComponent(folder) + '&uid=' + current.uid + '&part=' + encodeURIComponent(a.part) + '&inline=1';
			img.alt = a.name;
			img.title = a.name + ' (' + size(a.size) + ')';
			img.loading = 'lazy';
			el.appendChild(img);
		});
	}

	function renderBody(images) {
		var m = current;
		var both = m.hasHtml && m.text;
		$('viewBar').hidden = !m.hasHtml;
		$('showText').hidden = !both;
		$('showHtml').hidden = !both;
		$('images').hidden = !m.hasHtml || showing !== 'html';
		var htmlOn = m.hasHtml && showing === 'html';
		$('html').hidden = !htmlOn;
		$('text').hidden = htmlOn;
		renderText($('text'), m.text || (m.hasHtml ? '' : '(no text)'));
		renderImages($('textImages'), htmlOn ? [] : m.attachmentList || []);
		if (htmlOn) {
			$('html').src = base + 'api/mail/html?folder=' + encodeURIComponent(folder) + '&uid=' + m.uid + (images ? '&images=1' : '');
		} else {
			$('html').removeAttribute('src');
		}
	}

	function size(n) { return n > 1048576 ? (n / 1048576).toFixed(1) + ' MB' : n > 1024 ? Math.round(n / 1024) + ' KB' : n + ' bytes'; }

	function markSeen(uid) {
		var li = document.querySelector('#messageList li[data-uid="' + uid + '"]');
		document.querySelectorAll('#messageList li.current').forEach(function (x) { x.classList.remove('current'); });   // only one row is the open message
		if (li) { li.classList.remove('unread'); li.classList.add('current'); }
		loadFolders().catch(function () {});
	}

	$('showText').addEventListener('click', function () { showing = 'text'; renderBody(false); });
	$('showHtml').addEventListener('click', function () { showing = 'html'; renderBody(false); });
	$('images').addEventListener('click', function () { renderBody(true); });

	// ---------------------------------------------------------------- changing a message
	function change(path, body, done) {
		postJson(path, body).then(done || function () {}).catch(failed);
	}

	$('flag').addEventListener('click', function () {
		if (!current) { return; }
		var on = !current.flagged;
		change('mail/flags', { folder: folder, uids: [current.uid], add: on ? ['\\Flagged'] : [], remove: on ? [] : ['\\Flagged'] }, function () {
			current.flagged = on; $('flag').textContent = on ? 'Unflag' : 'Flag'; loadMessages(true);
		});
	});

	$('unread').addEventListener('click', function () {
		if (!current) { return; }
		change('mail/flags', { folder: folder, uids: [current.uid], remove: ['\\Seen'] }, function () { loadMessages(true); loadFolders(); say('Marked unread'); });
	});

	function afterGone() {
		current = null; showReader(false); panes('list'); loadFolders(); loadMessages(true);
	}

	$('delete').addEventListener('click', function () {
		if (!current) { return; }
		var inTrash = folderUse(folder) === 'trash';
		if (inTrash && !window.confirm('Delete this message for good?')) { return; }
		change('mail/delete', { folder: folder, uids: [current.uid] }, function () { say(inTrash ? 'Deleted' : 'Moved to Trash'); afterGone(); });
	});

	$('moveTo').addEventListener('change', function () {
		var to = $('moveTo').value;
		$('moveTo').value = '';
		if (!current || !to || to === folder) { return; }
		change('mail/move', { folder: folder, to: to, uids: [current.uid] }, function () { say('Moved'); afterGone(); });
	});

	$('back').addEventListener('click', function () { panes('list'); });
	$('menu').addEventListener('click', function () { panes('folders'); });

	function panes(which) {
		$('panes').className = 'show-' + which;
	}

	// ---------------------------------------------------------------- writing
	function quoted(m) {
		var who = names(m.from);
		var when = m.date ? new Date(m.date).toLocaleString() : '';
		return '\n\nOn ' + when + ', ' + who + ' wrote:\n' + (m.text || '').split('\n').map(function (l) { return '> ' + l; }).join('\n');
	}

	function openComposer(fields, title) {
		compose = { uploads: [], replyTo: fields.inReplyTo || '', references: fields.references || '', draftUid: fields.draftUid || '' };
		$('composeTitle').textContent = title;
		$('to').value = fields.to || ''; $('cc').value = fields.cc || ''; $('bcc').value = '';
		$('ccRow').hidden = !fields.cc; $('bccRow').hidden = true;
		$('composeSubject').value = fields.subject || '';
		$('body').value = fields.text || '';
		$('files').textContent = '';
		$('composeStatus').textContent = '';
		$('composer').showModal();
		(fields.to ? $('body') : $('to')).focus();
	}

	function subjectWith(prefix, s) {
		s = s || '';
		return s.toLowerCase().indexOf(prefix.toLowerCase()) === 0 ? s : prefix + s;
	}

	$('compose').addEventListener('click', function () { openComposer({}, 'New message'); });
	// the sender of the open message, or its domain, goes into the user's own allow or deny list
	function senderParts() {
		var f = current && current.from && current.from.length ? current.from[0].address : '';
		var at = f.lastIndexOf('@');
		return at > 0 ? { address: f.toLowerCase(), domain: f.slice(at + 1).toLowerCase() } : null;
	}
	$('sender').addEventListener('click', function () {
		var s = senderParts();
		if (!s) { say('This message has no sender address.', true); return; }
		// the choices: the address, then the domain and each parent domain (never just the last label)
		var choices = [s.address], labels = s.domain.split('.');
		for (var k = 0; k < labels.length - 1; k++) { choices.push(labels.slice(k).join('.')); }
		var box = $('senderChoices');
		box.textContent = '';
		choices.forEach(function (c) {
			var b = document.createElement('button');
			b.type = 'button'; b.className = 'link'; b.textContent = c;
			b.title = c === s.address ? 'Only this sender' : 'Everyone at ' + c + ' and its subdomains';
			b.addEventListener('click', function () { $('senderValue').value = c; $('senderValue').focus(); });
			box.appendChild(b);
		});
		$('senderExample').textContent = s.address;
		$('senderExampleDomain').textContent = labels.length > 2 ? labels.slice(1).join('.') : s.domain;
		$('senderValue').value = s.address;
		$('senderMessage').textContent = '';
		$('senderDialog').showModal();
	});
	function senderAdd(action) {
		var value = $('senderValue').value.trim();
		if (!value) { $('senderMessage').textContent = 'Enter an address or a domain.'; return; }
		postJson('account/access', { entry: action + ' ' + value }).then(function () {
			$('senderDialog').close();
			say(action === 'deny' ? 'Mail from ' + value + ' will be refused' : action === 'junk' ? 'Mail from ' + value + ' will go to Junk' : 'Allowing mail from ' + value);
		}).catch(function (e) { $('senderMessage').textContent = e.message; });
	}
	$('senderAllow').addEventListener('click', function () { senderAdd('allow'); });
	$('senderJunk').addEventListener('click', function () { senderAdd('junk'); });
	$('senderDeny').addEventListener('click', function () { senderAdd('deny'); });
	$('senderCancel').addEventListener('click', function () { $('senderDialog').close(); });
	$('senderDialog').querySelector('form').addEventListener('submit', function (ev) { ev.preventDefault(); });
	$('source').addEventListener('click', function () {
		if (!current) { return; }
		window.open(base + 'api/mail/source?folder=' + encodeURIComponent(folder) + '&uid=' + current.uid, '_blank', 'noopener');
	});
	$('reply').addEventListener('click', function () {
		if (!current) { return; }
		var to = (current.replyTo && current.replyTo.length ? current.replyTo : current.from);
		openComposer({ to: names(to), subject: subjectWith('Re: ', current.subject), text: quoted(current), inReplyTo: current.messageId, references: '' }, 'Reply');
	});
	$('replyAll').addEventListener('click', function () {
		if (!current) { return; }
		var me = $('who').textContent.toLowerCase();
		var to = (current.replyTo && current.replyTo.length ? current.replyTo : current.from);
		var cc = (current.to || []).concat(current.cc || []).filter(function (a) { return a.address.toLowerCase() !== me; });
		openComposer({ to: names(to), cc: names(cc), subject: subjectWith('Re: ', current.subject), text: quoted(current), inReplyTo: current.messageId }, 'Reply to all');
	});
	$('forward').addEventListener('click', function () {
		if (!current) { return; }
		var head = '\n\n---------- Forwarded message ----------\nFrom: ' + names(current.from) + '\nDate: ' + (current.date ? new Date(current.date).toLocaleString() : '') +
			'\nSubject: ' + (current.subject || '') + '\nTo: ' + names(current.to) + '\n\n' + (current.text || '');
		openComposer({ subject: subjectWith('Fwd: ', current.subject), text: head }, 'Forward');
	});
	$('editDraft').addEventListener('click', function () {
		if (!current) { return; }
		openComposer({ to: names(current.to), cc: names(current.cc), subject: current.subject, text: current.text, draftUid: String(current.uid) }, 'Draft');
	});

	$('showCc').addEventListener('click', function () { $('ccRow').hidden = false; $('cc').focus(); });
	$('showBcc').addEventListener('click', function () { $('bccRow').hidden = false; $('bcc').focus(); });

	$('attach').addEventListener('change', function () {
		var input = $('attach');
		Array.prototype.forEach.call(input.files, function (file) {
			var c = compose;
			$('composeStatus').textContent = 'Attaching ' + file.name + '…';
			api('mail/upload?name=' + encodeURIComponent(file.name) + '&type=' + encodeURIComponent(file.type || 'application/octet-stream'),
				{ method: 'POST', headers: { 'X-Mail-Csrf': csrf || '', 'Content-Type': 'application/octet-stream' }, body: file })
				.then(read).then(function (u) {
					if (c !== compose) { return; }
					c.uploads.push(u.id);
					var li = document.createElement('li');
					var t = document.createElement('span'); t.textContent = u.name + ' (' + size(u.size) + ')';
					var rm = document.createElement('button'); rm.type = 'button'; rm.className = 'link'; rm.textContent = 'Remove';
					rm.addEventListener('click', function () {
						postJson('mail/upload-remove', { id: u.id }).then(function () { c.uploads = c.uploads.filter(function (x) { return x !== u.id; }); li.remove(); }).catch(function (e) { $('composeStatus').textContent = e.message; });
					});
					li.appendChild(t); li.appendChild(rm);
					$('files').appendChild(li);
					$('composeStatus').textContent = '';
				}).catch(function (e) { $('composeStatus').textContent = e.message; });
		});
		input.value = '';
	});

	function composed() {
		return { to: $('to').value, cc: $('cc').value, bcc: $('bcc').value, subject: $('composeSubject').value, text: $('body').value,
			attachments: compose.uploads, inReplyTo: compose.replyTo, references: compose.references, draftUid: compose.draftUid };
	}

	$('send').addEventListener('click', function () {
		$('composeStatus').textContent = 'Sending…';
		$('send').disabled = true;
		postJson('mail/send', composed()).then(function (r) {
			$('composer').close(); compose = null;
			say(r.saved ? 'Message sent' : 'Message sent, but it could not be saved in Sent');
			loadFolders(); if (folder === 'Drafts' || folderUse(folder) === 'sent') { loadMessages(true); }
		}).catch(function (e) { $('composeStatus').textContent = e.message; }).then(function () { $('send').disabled = false; });
	});

	$('saveDraft').addEventListener('click', function () {
		$('composeStatus').textContent = 'Saving…';
		postJson('mail/draft', composed()).then(function (r) {
			compose.draftUid = String(r.uid);
			$('composeStatus').textContent = 'Draft saved';
			loadFolders();
		}).catch(function (e) { $('composeStatus').textContent = e.message; });
	});

	$('discard').addEventListener('click', function () {
		var c = compose;
		compose = null;
		$('composer').close();
		if (c) { c.uploads.forEach(function (id) { postJson('mail/upload-remove', { id: id }).catch(function () {}); }); }
	});
	$('composer').addEventListener('cancel', function (ev) { ev.preventDefault(); $('discard').click(); });

	// ---------------------------------------------------------------- the settings menu
	function settingsClose() { $('settingsMenu').hidden = true; $('settingsBtn').setAttribute('aria-expanded', 'false'); }
	$('settingsBtn').addEventListener('click', function (ev) {
		ev.stopPropagation();
		var open = $('settingsMenu').hidden;
		$('settingsMenu').hidden = !open;
		$('settingsBtn').setAttribute('aria-expanded', open ? 'true' : 'false');
		if (open) { $('folderMenu').focus(); }
	});
	document.addEventListener('click', settingsClose);
	document.addEventListener('keydown', function (ev) { if (ev.key === 'Escape') { settingsClose(); } });
	$('settingsMenu').addEventListener('click', settingsClose);

	// ---------------------------------------------------------------- managing folders
	function folderMessage(text) { $('folderError').textContent = text || ''; }

	$('folderMenu').addEventListener('click', function () {
		fillSelect($('folderPick'), false);
		$('folderPick').value = folder;
		$('folderName').value = '';
		folderMessage('');
		$('folderDialog').showModal();
	});
	$('folderClose').addEventListener('click', function () { $('folderDialog').close(); });
	function folderAction(body, then) {
		postJson('mail/folder', body).then(function () { return loadFolders(); }).then(function () { folderMessage(''); $('folderDialog').close(); if (then) { then(); } }).catch(function (e) { folderMessage(e.message); });
	}
	$('folderCreate').addEventListener('click', function () {
		var name = $('folderName').value.trim();
		if (!name) { folderMessage('Type the new folder\'s name'); return; }
		folderAction({ action: 'create', name: name });
	});
	$('folderRename').addEventListener('click', function () {
		var name = $('folderName').value.trim(), old = $('folderPick').value;
		if (!name) { folderMessage('Type the new name'); return; }
		folderAction({ action: 'rename', name: old, newName: name }, function () { if (folder === old) { openFolder(name); } });
	});
	$('folderDelete').addEventListener('click', function () {
		var old = $('folderPick').value;
		if (!window.confirm('Delete the folder ' + old + ' and the messages in it?')) { return; }
		folderAction({ action: 'delete', name: old }, function () { if (folder === old) { openFolder('INBOX'); } });
	});

	// ---------------------------------------------------------------- aliases and forwarding
	function accountMessage(text) { $('accountMessage').textContent = text || ''; $('accessMessage').textContent = text || ''; }

	function listItem(list, text, note, waiting, onRemove, label) {
		var li = document.createElement('li');
		if (waiting) { li.className = 'waiting'; }
		var span = document.createElement('span');
		span.className = 'grow';
		span.textContent = text + (note ? ' (' + note + ')' : '');
		li.appendChild(span);
		var b = document.createElement('button');
		b.type = 'button';
		b.className = 'link';
		b.textContent = label || 'Remove';
		b.addEventListener('click', onRemove);
		li.appendChild(b);
		list.appendChild(li);
	}

	function renderAccount(a) {
		var domain = a.user.indexOf('@') >= 0 ? a.user.substring(a.user.lastIndexOf('@')) : '';
		$('aliasDomain').textContent = domain;
		var aliases = $('aliasList'), forwards = $('forwardList2');
		aliases.textContent = '';
		forwards.textContent = '';
		if (!a.aliases.length) { listItem(aliases, 'none', '', true, function () {}, ''); aliases.lastChild.lastChild.hidden = true; }
		a.aliases.forEach(function (x) {
			listItem(aliases, x, '', false, function () { accountAction('alias-remove', { name: x }); });
		});
		a.forwards.forEach(function (x) {
			listItem(forwards, x, '', false, function () { accountAction('forward-remove', { address: x }); });
		});
		a.pending.forEach(function (p) {
			listItem(forwards, p.address, 'waiting for its owner to confirm', true, function () { accountAction('pending-cancel', { id: p.id }); }, 'Cancel');
		});
		var access = $('accessList'), domainAccess = $('domainAccessList');
		access.textContent = '';
		domainAccess.textContent = '';
		if (!a.access.length) { listItem(access, 'none', '', true, function () {}, ''); access.lastChild.lastChild.hidden = true; }
		a.access.forEach(function (x) {
			listItem(access, x, '', false, function () { accountAction('access-remove', { entry: x }); });
		});
		$('domainAccessHint').hidden = !a.domainAccess.length;
		a.domainAccess.forEach(function (x) {
			listItem(domainAccess, x, '', true, function () {}, '');
			domainAccess.lastChild.lastChild.hidden = true;
		});
		if (!a.forwards.length && !a.pending.length) { listItem(forwards, 'none', '', true, function () {}, ''); forwards.lastChild.lastChild.hidden = true; }
	}

	function accountAction(path, body, then) {
		accountMessage('');
		return postJson('account/' + path, body).then(function (a) { renderAccount(a); if (then) { then(); } }).catch(function (e) { accountMessage(e.message); });
	}

	$('accountMenu').addEventListener('click', function () {
		accountMessage('');
		$('aliasName').value = '';
		$('forwardAddress').value = '';
		getJson('account').then(function (a) { renderAccount(a); $('accountDialog').showModal(); }).catch(failed);
	});
	$('accessMenu').addEventListener('click', function () {
		accountMessage('');
		$('accessValue').value = '';
		getJson('account').then(function (a) { renderAccount(a); $('accessDialog').showModal(); }).catch(failed);
	});
	$('accessClose').addEventListener('click', function () { $('accessDialog').close(); });
	$('accountClose').addEventListener('click', function () { $('accountDialog').close(); });
	$('aliasAdd').addEventListener('click', function () {
		var name = $('aliasName').value.trim();
		if (!name) { accountMessage('Type the name'); return; }
		accountAction('alias', { name: name }, function () { $('aliasName').value = ''; });
	});
	$('accessAdd').addEventListener('click', function () {
		var value = $('accessValue').value.trim();
		if (!value) { accountMessage('Type the address, network, sender or domain'); return; }
		accountAction('access', { entry: $('accessAction').value + ' ' + value }, function () { $('accessValue').value = ''; });
	});
	$('forwardAdd').addEventListener('click', function () {
		var address = $('forwardAddress').value.trim();
		if (!address) { accountMessage('Type the address'); return; }
		accountAction('forward', { address: address }, function () {
			$('forwardAddress').value = '';
			accountMessage('If that address is outside, a message was sent to it asking for confirmation');
		});
	});

	// ---------------------------------------------------------------- change password
	function pwMessage(text) { $('pwMessage').textContent = text || ''; }
	// Manage files (an administrator): the Files viewer, in a tab of its own so the mail stays where it is
	$('filesMenu').addEventListener('click', function () { window.open('parley-files/viewer.html', '_blank', 'noopener'); });

	$('passwordMenu').addEventListener('click', function () {
		$('pwCurrent').value = ''; $('pwNew').value = ''; $('pwAgain').value = '';
		pwMessage('');
		$('passwordDialog').showModal();
		$('pwCurrent').focus();
	});
	$('pwClose').addEventListener('click', function () { $('pwCurrent').value = ''; $('pwNew').value = ''; $('pwAgain').value = ''; $('passwordDialog').close(); });
	$('pwSave').addEventListener('click', function () {
		pwMessage('');
		if (!$('pwCurrent').value) { pwMessage('Type your current password'); return; }
		if ($('pwNew').value.length < 8) { pwMessage('The new password needs at least 8 characters'); return; }
		if ($('pwNew').value !== $('pwAgain').value) { pwMessage('The new passwords are different'); return; }
		postJson('account/password', { current: $('pwCurrent').value, password: $('pwNew').value }).then(function () {
			$('pwCurrent').value = ''; $('pwNew').value = ''; $('pwAgain').value = '';
			$('passwordDialog').close();
			say('Password changed');
		}).catch(function (e) { pwMessage(e.message); });
	});
	$('passwordDialog').querySelector('form').addEventListener('submit', function (ev) { ev.preventDefault(); });

	// (Enter in a field of a dialog must not close it)
	$('composeForm').addEventListener('submit', function (ev) { ev.preventDefault(); });
	$('folderDialog').querySelector('form').addEventListener('submit', function (ev) { ev.preventDefault(); });
	$('accountDialog').querySelector('form').addEventListener('submit', function (ev) { ev.preventDefault(); });
	$('accessDialog').querySelector('form').addEventListener('submit', function (ev) { ev.preventDefault(); });

	// ---------------------------------------------------------------- start
	api('session').then(function (r) { return r.json(); }).then(show).catch(function () { show({ loggedIn: false }); });
})();
