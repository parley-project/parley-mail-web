# parley-mail-web

Web mail for the Parley mail suite: a war with the context root **mail**, where the suite's mail users read
and send their mail in a browser. It looks like the other Parley web applications (the `parley-brand` look, with its
Look and feel dialog for themes) and is a *client* of the suite's servers: it reads mail from an IMAP server and
sends it through an SMTP submission server, as any mail program does, and logs users in with the suite's user
registry.

## What it does

- Log in with the mail address and password. Only a user of the suite's user registry (the same users file as the
  mail servers, the admin, FTP and fsh) can log in. The registry decides first: an unknown user is refused
  before any server is looked up.
- Folders with unread counts; create, rename and delete folders (Inbox and the special folders stay).
- The messages of a folder, a page at a time, newest first; search by subject, sender and recipient.
- Read a message: headers, plain text, or its HTML made safe (see below), attachments to download.
- Reply, reply to all, forward, compose with attachments; Cc and Bcc; save and edit drafts.
- Flag, mark unread, move, delete (to Trash; deleting in Trash is for good).
- A copy of every sent message is saved in Sent (with its Bcc line).
- Settings (the menu icon at the top right): Manage folders, Aliases and forwarding, and Change password. Aliases and forwarding: a user manages their own aliases and the
  addresses their mail is copied to. They are attributes of the user in the user registry (`alias.<name>@<domain>=true`,
  `forward`), which the registry lets an active user change for their own account (the war's users file must be
  writable by the web container's user). An alias is a name in the user's own domain, not used by a user, a group or another
  alias, and not a role name (postmaster, abuse, root, admin and the like); at most 10. A forward goes to at most 5 addresses,
  never the user's own. An address that is not a user of the registry waits (`forward.pending.<id>`, three days) until its owner
  opens the link in the message mailed to it and presses Confirm.
  Change password asks for the current password (at most 5 wrong tries per login), takes a new one of 8 to 256 characters
  and sets it in the registry for the user's own account; the login session carries on with the new one, other logins
  with the old password must log in again.

## Finding the mail servers

The user's mail domain is the part of the user name after the `@`. The servers are found with DNS, as mail
programs do (RFC 6186):

| | |
|---|---|
| IMAP | the SRV record `_imaps._tcp.DOMAIN` (TLS), then `_imap._tcp.DOMAIN` (STARTTLS) |
| sending | the SRV record `_submission._tcp.DOMAIN` (STARTTLS, port 587) |
| no SRV record | the host `mail.DOMAIN` if it has an address, else the domain's first MX host; IMAP over TLS on 993, submission with STARTTLS on 587 |

A server's certificate is checked (set `parley.mail.web.trustAllCertificates=true` only for a test). Sending uses
STARTTLS; the server's own settings can replace DNS for either server (below), which is also how the tests and a
development setup point at their servers. The answers are kept for five minutes.

## Settings

A setting is the environment variable (its name in upper case with dots as underscores), else the system
property, else the settings files: `parley-mail.properties`, then `parley-mail-web.properties` in the suite's
settings folder (`/etc/parley`, or the folder `PARLEY_CONF` names; a later file wins). Or name the files with the
context parameter or system property `parley.mail.web.settings` (comma separated).

| Setting | |
|---|---|
| `parley.iam.registry` | the class of the suite's user registry (made with its no-argument constructor and initialized with the prefix `parley.mail.web`): **needed**, the same one the mail servers use. The application doesn't start without it, or if it can't be made |
| `parley.iam.registry.file` | for a file registry (`us.bringardner.parley.net.server.FileUserRegistry`), its users file (a path or a `filesource:` URL), unless `parley.mail.web.file` names one |
| `parley.mail.web.imap.host`, `.port`, `.security` | the IMAP server, in place of DNS (security `TLS`, `STARTTLS` or `NONE`; default `TLS` and 993) |
| `parley.mail.web.smtp.host`, `.port`, `.security` | the submission server, in place of DNS (default `STARTTLS` and 587) |
| `parley.mail.web.trustAllCertificates` | accept any server certificate (default `false`) |
| `parley.mail.web.maxAttachmentMb` | the most in attachments of one message (default 25) |
| `parley.mail.web.pageSize` | messages in a page (default 50) |
| `parley.mail.web.timeoutMs` | connect and read timeout of the servers (default 30000) |

## Manage files (administrators)

A user who holds the registry's `admin` permission, and has a `userRoot`, sees **Manage files** in the settings
menu. It opens the Files viewer ([parley-files-viewer-web](https://github.com/parley-project/parley-files-viewer-web))
on the user's folder in the FTP area, the same files the FTP server gives that user. The viewer has no login of its
own: it answers from the web mail's login session and its token. The option is there only when the settings name the
mail store (`parley.mail.root` or `parley.mail.dataStore`, and optionally `parley.mail.ftp.root`, `primaryRoot`,
`domainRoot`: the settings the suite's servers use, read by `FtpArea` in parley-mail). Favorites are off. Whether a
user is an administrator is decided when the user logs in.

**Connect.** An administrator of the primary domain (the one whose folder is the top of the FTP area) also has
*Connect to a server* in the Go menu, to open an **ftp** or **sftp** server from the web server, as fsh's `connect`
does. Administrators of other domains have none. The rules (`ManageConnect`):

- any host, except an address that only means this machine or the network next to it (loopback, `0.0.0.0`, link-local
  such as the cloud's metadata address 169.254.169.254, multicast);
- an sftp server's key must be in the known_hosts file named by `parley.mail.web.knownHosts` (default
  `/etc/parley/known_hosts`, which the web server must be able to write; it is made when the first key is trusted).
  A server not in it shows its fingerprint and the user may **Trust** it, as fsh's `trust-host` does: the key is fetched
  again when the user clicks, and added only if its fingerprint is the one shown. A key that differs from the trusted
  one is never replaced here (edit the file after asking the server's owner);
- an sftp login is a password or a **private key**: the text of a key file the user picks on their own computer (or
  pastes), or a key file in their own files (read through their own files, never a file of the server). The key is held
  in memory for the connection only, never written or logged. A key with a passphrase is refused (the engine passes
  none). A password or key that starts with `@` is never read as a reference to a secret of the server;
- the password is not kept, and a connection closes when the login session ends.

## Safety

- Login: a header a form on another site can't send, a same-origin check, five failures from one address lock it for
  a minute, failures are answered slowly and always the same way, a new session id at login, a CSRF token for every
  change, session cookie HttpOnly and SameSite=Strict (set `<secure>` in `web.xml` when the pages are served over
  HTTPS, as they should be).
- The user's password is kept in the session (the mail servers need it for each connection) and wiped when the session
  ends. Set a short session timeout.
- A message's HTML is made safe twice: an allow-list sanitizer (no scripts, no styles that load anything, links only to
  http, https and mailto, images only from the message itself), and a page with a strict Content-Security-Policy shown
  in a sandboxed frame. Remote images (trackers) are blocked until the reader asks for them.
- Attachments are always downloaded, never shown by the browser (except images the page shows itself).

## Building and deploying

```
mvn package          # target/mail.war
```

Copy `mail.war` to Tomcat 10.1's `webapps`: it is served at `/mail` and needs the settings `parley.iam.registry` and, for a file registry, `parley.iam.registry.file`
(for example in `/etc/parley/parley-mail.properties`, which the mail suite already has).

## Running it while developing

- `DevServer` (test sources): Run As > Java Application, then open http://localhost:8080/mail/. Give it the settings
  above as system properties.
- `DevMail` (test sources): starts a real IMAP and SMTP server, two users (ann@example.test and bob@example.test,
  password `secret`) and a few messages, and runs the web mail on them.

The tests run the web application in an embedded Tomcat against a real IMAP server and a real SMTP submission server.
