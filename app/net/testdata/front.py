"""TLS servers with good and bad certificates, and a proxy, in front of the test's own server.

usage: front.py PORT DIR [BASE]

PORT is the plain server on 127.0.0.1 that gets every byte. The certificates are made in DIR, with a
new authority DIR/ca.pem. With BASE the ports are BASE, BASE+1 and so on, otherwise free ones. Prints
one line, `good=PORT self=PORT wronghost=PORT expired=PORT proxy=PORT`, and ends when stdin ends.
"""
import os, socket, ssl, subprocess, sys, threading

KINDS = ('good', 'self', 'wronghost', 'expired')
SAN = 'DNS:localhost,DNS:api.example.test,IP:127.0.0.1'
KEY = ['-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:P-256', '-nodes']
CA_CONF = '[ca]\ndefault_ca=x\n[x]\ndatabase=index\nserial=serial\nnew_certs_dir=.\ndefault_md=sha256\npolicy=p\n[p]\ncommonName=supplied\n'


def make_certificates(folder):
    def openssl(*args):
        done = subprocess.run(['openssl', *args], cwd=folder, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        if done.returncode != 0:
            sys.exit('front.py: openssl ' + ' '.join(args) + ': ' + str(done.returncode) + '\n' + done.stdout.decode(errors='replace'))

    def write(name, text):
        with open(os.path.join(folder, name), 'w') as f:
            f.write(text)

    write('req.cnf', '[req]\ndistinguished_name=d\n[d]\n[ca]\nbasicConstraints=critical,CA:TRUE\nkeyUsage=critical,keyCertSign\nsubjectKeyIdentifier=hash\n'
          '[leaf]\nsubjectAltName=' + SAN + '\n')
    openssl('req', '-x509', '-config', 'req.cnf', '-extensions', 'ca', *KEY, '-keyout', 'ca.key', '-out', 'ca.pem', '-days', '30', '-subj', '/CN=Test authority')
    openssl('req', '-x509', '-config', 'req.cnf', '-extensions', 'leaf', *KEY, '-keyout', 'self.key', '-out', 'self.crt', '-days', '30', '-subj', '/CN=localhost')
    write('ca.cnf', CA_CONF)
    write('index', '')
    write('serial', '01')
    for name, san, dates in (('good', SAN, ['-days', '30']), ('wronghost', 'DNS:other.example.test', ['-days', '30']),
                             ('expired', SAN, ['-startdate', '200101000000Z', '-enddate', '210101000000Z'])):
        write(name + '.ext', 'subjectAltName=' + san + '\nbasicConstraints=CA:FALSE\nextendedKeyUsage=serverAuth\nsubjectKeyIdentifier=hash\nauthorityKeyIdentifier=keyid\n')
        openssl('req', '-config', 'req.cnf', *KEY, '-keyout', name + '.key', '-out', name + '.csr', '-subj', '/CN=' + name)
        openssl('ca', '-batch', '-config', 'ca.cnf', '-cert', 'ca.pem', '-keyfile', 'ca.key', '-in', name + '.csr', '-extfile', name + '.ext', *dates, '-out', name + '.crt', '-notext')


def copy(a, b):
    try:
        while data := a.recv(65536):
            b.sendall(data)
    except OSError:
        pass
    # A TLS socket cannot be half closed, and here either end is the end of both.
    for s in (a, b):
        try:
            s.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass


def join(a, b):
    threading.Thread(target=copy, args=(a, b), daemon=True).start()
    copy(b, a)
    a.close()
    b.close()


def dial(port):
    s = socket.create_connection(('127.0.0.1', port))
    s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    return s


def tls_client(s, context, port):
    try:
        s = context.wrap_socket(s, server_side=True)
    except (OSError, ssl.SSLError):
        s.close()
        return
    join(s, dial(port))


def proxy_client(s, port, https):
    head = b''
    while b'\r\n\r\n' not in head:
        data = s.recv(65536)
        if not data:
            return s.close()
        head += data
    if not head.startswith(b'CONNECT '):
        up = dial(port)
        up.sendall(head)
        return join(s, up)
    # Tell the test's server what the proxy got to see.
    seen = head.replace(b'\r\n', b'|')
    with dial(port) as up:
        up.sendall(b'GET /tunnel HTTP/1.1\r\nX-Seen: ' + seen + b'\r\n\r\n')
        up.recv(100)
    s.sendall(b'HTTP/1.1 200 OK\r\n\r\n')
    join(s, dial(https))


def listen(port, handle, *args):
    server = socket.create_server(('127.0.0.1', port), backlog=64)

    def loop():
        while True:
            s, _ = server.accept()
            s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            threading.Thread(target=handle, args=(s, *args), daemon=True).start()
    threading.Thread(target=loop, daemon=True).start()
    return server.getsockname()[1]


def main():
    port, folder = int(sys.argv[1]), sys.argv[2]
    base = int(sys.argv[3]) if len(sys.argv) > 3 else 0
    make_certificates(folder)
    ports = {}
    for i, name in enumerate(KINDS):
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(os.path.join(folder, name + '.crt'), os.path.join(folder, name + '.key'))
        ports[name] = listen(base and base + i, tls_client, context, port)
    ports['proxy'] = listen(base and base + len(KINDS), proxy_client, port, ports['good'])
    print(' '.join(f'{k}={v}' for k, v in ports.items()), flush=True)
    sys.stdin.read()


main()
