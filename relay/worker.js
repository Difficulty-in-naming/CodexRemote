// Private installation: a single desktop control connection, one pair of sockets per TLS stream.
import { DurableObject } from "cloudflare:workers";

const reject = status => new Response(null, { status });
const ticket = /^[0-9a-f]{64}$/;
function authenticated(request, key) {
  const auth = request.headers.get("Authorization");
  if (!key || !auth) return false;
  const encoder = new TextEncoder();
  const a = encoder.encode(auth), b = encoder.encode("Bearer " + key);
  return a.length === b.length && crypto.subtle.timingSafeEqual(a, b);
}

export default {
  fetch(request, env) {
    const { pathname, search } = new URL(request.url);
    if (request.method !== "GET" || search || request.headers.get("Upgrade")?.toLowerCase() !== "websocket")
      return reject(404);
    if (pathname !== "/phone" && !authenticated(request, env.HOST_KEY)) return reject(403);
    return env.ROOM.getByName("private").fetch(request);
  }
};

export class Room extends DurableObject {
  one(tag) {
    return this.ctx.getWebSockets(tag).find(s => s.readyState === WebSocket.OPEN);
  }

  fetch(request) {
    const path = new URL(request.url).pathname;
    const control = this.one("control");
    const [client, socket] = Object.values(new WebSocketPair());
    if (path === "/host") {
      const key = request.headers.get("X-Visitor");
      if (!key || !ticket.test(key)) return reject(400);
      if (control) {
        control.close(4001, "Replaced");
        for (const phone of this.ctx.getWebSockets("phone")) phone.close(4002, "Host replaced");
      }
      this.ctx.acceptWebSocket(socket, ["control"]);
      socket.serializeAttachment({ key });
    } else if (path === "/phone") {
      if (!control || !authenticated(request, control.deserializeAttachment().key)) return reject(403);
      if (this.ctx.getWebSockets("phone").length >= 24) return reject(429);
      const id = crypto.randomUUID();
      this.ctx.acceptWebSocket(socket, ["phone", "phone:" + id]);
      socket.serializeAttachment({ peer: "data:" + id });
      control.send(id);
    } else if (/^\/data\/[0-9a-f-]{36}$/.test(path)) {
      const id = path.slice(6);
      const phone = this.one("phone:" + id);
      if (!control || !phone || this.one("data:" + id)) return reject(409);
      this.ctx.acceptWebSocket(socket, ["data:" + id]);
      socket.serializeAttachment({ peer: "phone:" + id });
      phone.send("ready");
    } else return reject(404);
    return new Response(null, { status: 101, webSocket: client });
  }

  webSocketMessage(socket, message) {
    const { peer } = socket.deserializeAttachment();
    if (!peer || typeof message === "string" || message.byteLength > 65536) {
      socket.close(1008, "Invalid frame");
      return;
    }
    const other = this.one(peer);
    if (other) other.send(message);
    else socket.close(4002, "Peer unavailable");
  }

  webSocketClose(socket) {
    if (socket.readyState === WebSocket.CLOSING) socket.close(1000, "Closed");
    const { peer } = socket.deserializeAttachment();
    if (peer) this.one(peer)?.close(1000, "Peer closed");
    else if (!this.one("control")) {
      for (const phone of this.ctx.getWebSockets("phone")) phone.close(4002, "Host offline");
    }
  }

  webSocketError(socket) { this.webSocketClose(socket); }
}
