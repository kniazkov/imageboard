# Private QA-only forwarding of the normal local browser connection from a distinct loopback address.
import socket, socketserver, select, sys
class Relay(socketserver.BaseRequestHandler):
    def handle(self):
        try:
            remote = socket.create_connection(('127.0.0.1', int(sys.argv[1])), 4, ('127.0.0.2', 0))
        except ConnectionRefusedError:
            # Browser background connections may overlap the intentional application restart.
            return
        with remote:
            remote.settimeout(None)
            others={self.request:remote,remote:self.request}
            while True:
                ready,_,_=select.select(others,[],[],90)
                if not ready:
                    break
                for source in ready:
                    block=source.recv(65536)
                    if not block:
                        return
                    others[source].sendall(block)
class Server(socketserver.ThreadingTCPServer):
    daemon_threads=True
with Server(('127.0.0.1',0),Relay) as server:
    print(server.server_address[1], flush=True)
    server.serve_forever()
