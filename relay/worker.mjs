// ClipShot relay on Cloudflare Workers. Deploy: npx wrangler deploy
import {DurableObject} from 'cloudflare:workers';
import {parse, Room} from './core.mjs';

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (url.pathname === '/') return new Response('ClipShot relay is running.\n');
    if (request.headers.get('upgrade') !== 'websocket') return new Response('websocket only\n', {status: 426});
    const who = await parse(url, request.headers, env.RELAY_KEY);
    if (who.error) return new Response(who.error[1] + '\n', {status: who.error[0]});
    return env.ROOMS.get(env.ROOMS.idFromName(who.room)).fetch(request);
  },
};

export class RoomObject extends DurableObject {
  room = new Room(tag => this.ctx.getWebSockets(tag).filter(s => s.readyState === 1),
    (socket, tags) => this.ctx.acceptWebSocket(socket, tags));

  async fetch(request) {
    const who = await parse(new URL(request.url), request.headers, this.env.RELAY_KEY);
    if (who.error) return new Response(who.error[1] + '\n', {status: who.error[0]});
    const refused = this.room.refuse(who);
    if (refused) return new Response(refused + '\n', {status: 503});
    const [client, server] = Object.values(new WebSocketPair());
    this.room.join(server, who);
    return new Response(null, {status: 101, webSocket: client});
  }

  webSocketMessage(socket, data) { this.room.message(socket, this.ctx.getTags(socket), data); }
  webSocketClose(socket, code) {
    this.room.closed(socket, this.ctx.getTags(socket));
    try { socket.close(code === 1005 || code === 1006 ? 1000 : code); } catch { /* already closed */ }
  }
  webSocketError(socket) { this.room.closed(socket, this.ctx.getTags(socket)); }
}
