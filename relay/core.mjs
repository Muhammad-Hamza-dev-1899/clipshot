// The relay's rules, shared by the Cloudflare version (worker.mjs) and the plain Node version (server.mjs).
//
// A laptop "listens" in a room. A phone "dials" that room, the laptop "accepts", and from then on the relay
// passes bytes between the two. Those bytes are a TLS connection between phone and laptop, so the relay
// can't read them. The room's name is the SHA-256 of a token only the laptop has: no accounts, no database.

export const MAX_MESSAGE = 128 * 1024;
export const MAX_DIALS = 24; // open connections per laptop

const hex = bytes => [...new Uint8Array(bytes)].map(b => b.toString(16).padStart(2, '0')).join('');

/** Checks a request. Returns {role, room, conn} or {error: [status, text]}. */
export async function parse(url, headers, key) {
  const [, version, role, room, conn] = url.pathname.split('/');
  if (version !== 'v1' || !['listen', 'dial', 'accept'].includes(role) || !/^[0-9a-f]{40}$/.test(room ?? ''))
    return {error: [404, 'not found']};
  if (key && url.searchParams.get('key') !== key)
    return {error: [403, 'this relay needs a key']};
  if (role !== 'dial') {
    const token = (headers.get('authorization') ?? '').replace(/^Bearer /, '');
    const hash = hex(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(token)));
    if (hash.slice(0, 40) !== room)
      return {error: [403, 'not your room']};
  }
  if (role === 'accept' && !/^[0-9a-f]{16}$/.test(conn ?? ''))
    return {error: [404, 'not found']};
  return {role, room, conn};
}

function close(socket, code, why) {
  try { socket.close(code, why); } catch { /* already closed */ }
}

/**
 * One room. `sockets(tag)` lists the open sockets with that tag and `add(socket, tags)` starts one.
 * Everything is kept in the tags, so Cloudflare can put an idle room to sleep without losing anything.
 */
export class Room {
  constructor(sockets, add) {
    this.sockets = sockets;
    this.add = add;
  }

  /** Returns an error text, or null when the socket may join. */
  refuse({role, conn}) {
    if (role === 'dial') {
      if (!this.sockets('listen').length) return 'laptop offline';
      if (this.sockets('dial').length >= MAX_DIALS) return 'too many connections';
    }
    if (role === 'accept' && !this.sockets('dial:' + conn).length) return 'caller is gone';
    return null;
  }

  join(socket, {role, conn}) {
    if (role === 'listen') {
      for (const old of this.sockets('listen')) close(old, 4001, 'replaced');
      this.add(socket, ['listen']);
    } else if (role === 'dial') {
      const id = hex(crypto.getRandomValues(new Uint8Array(8)));
      this.add(socket, ['dial', 'dial:' + id]);
      for (const laptop of this.sockets('listen')) laptop.send('dial ' + id);
    } else {
      this.add(socket, ['accept:' + conn]);
      for (const phone of this.sockets('dial:' + conn)) phone.send('open');
    }
  }

  peers(tags) {
    for (const tag of tags) {
      const [side, id] = tag.split(':');
      if (id) return this.sockets((side === 'dial' ? 'accept:' : 'dial:') + id);
    }
    return [];
  }

  message(socket, tags, data) {
    const size = typeof data === 'string' ? data.length : data.byteLength;
    if (size > MAX_MESSAGE) return close(socket, 1009, 'too big');
    const peers = this.peers(tags);
    if (!peers.length && !tags.includes('listen')) return close(socket, 1002, 'nobody there yet');
    for (const peer of peers) peer.send(data);
  }

  closed(socket, tags) {
    for (const peer of this.peers(tags)) close(peer, 1000, 'other side closed');
  }
}
