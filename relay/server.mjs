// ClipShot relay for your own server. Start: PORT=8080 node server.mjs
// Put it behind something that provides https (Caddy, nginx, a hosting platform); phones only accept wss://.
import {createServer} from 'node:http';
import {WebSocketServer} from 'ws';
import {MAX_MESSAGE, parse, Room} from './core.mjs';

const rooms = new Map(); // room name -> Map(socket -> tags)
const wss = new WebSocketServer({noServer: true, maxPayload: MAX_MESSAGE, perMessageDeflate: false});

function room(name) {
  const members = rooms.get(name) ?? new Map();
  return {
    members,
    rules: new Room(tag => [...members].filter(([s, tags]) => tags.includes(tag) && s.readyState === 1).map(([s]) => s),
      (socket, tags) => { members.set(socket, tags); rooms.set(name, members); }),
  };
}

const server = createServer((request, response) => {
  response.writeHead(request.url === '/' ? 200 : 404).end('ClipShot relay is running.\n');
});

server.on('upgrade', async (request, socket, head) => {
  socket.on('error', () => {});
  const refuse = (status, text) =>
    socket.end(`HTTP/1.1 ${status} Refused\r\nConnection: close\r\nContent-Length: ${text.length}\r\n\r\n${text}`);
  let who;
  try {
    who = await parse(new URL(request.url, 'http://relay'), new Headers({authorization: request.headers.authorization ?? ''}),
      process.env.RELAY_KEY);
  } catch {
    return refuse(400, 'bad request');
  }
  if (who.error) return refuse(...who.error);
  const {members, rules} = room(who.room);
  const refused = rules.refuse(who);
  if (refused) return refuse(503, refused);
  wss.handleUpgrade(request, socket, head, ws => {
    ws.alive = true;
    ws.on('pong', () => { ws.alive = true; });
    ws.on('error', () => {});
    ws.on('message', (data, binary) => rules.message(ws, members.get(ws) ?? [], binary ? data : data.toString()));
    ws.on('close', () => {
      const tags = members.get(ws) ?? [];
      members.delete(ws);
      if (!members.size) rooms.delete(who.room);
      rules.closed(ws, tags);
    });
    rules.join(ws, who);
  });
});

setInterval(() => {
  for (const ws of wss.clients) {
    if (!ws.alive) ws.terminate();
    ws.alive = false;
    ws.ping();
  }
}, 40_000).unref();

server.listen(Number(process.env.PORT ?? 8080), process.env.HOST ?? '0.0.0.0',
  () => console.log('relay listening on', server.address().port));
