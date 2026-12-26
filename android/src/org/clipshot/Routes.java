package org.clipshot;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.util.Log;
import java.io.IOException;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;

/** The ways from this phone to the laptop. Which one to use is up to {@link Chooser}. */
final class Routes implements Chooser.Ways {
    private static final UUID SERVICE = UUID.fromString("7c1b5d1e-5a0c-4c55-9b7a-c11b5407c0de");
    private static final int BLUETOOTH_CONNECT_MS = 12_000;
    private static Routes instance;

    private final Context context;
    private final Store store;
    private final Chooser chooser = new Chooser(this, 1500, 25_000);
    private final Object radio = new Object(); // one Bluetooth attempt at a time
    private final Set<Socket> streams = new HashSet<>();
    private volatile Tunnel.Mux bluetooth;
    private Tunnel.Relay relay;
    private Link link;
    private String linkKey;
    /** Told when another route is in use. */
    volatile Runnable listener;

    static synchronized Routes get(Context c) {
        if (instance == null) instance = new Routes(c.getApplicationContext());
        return instance;
    }

    private Routes(Context c) {
        context = c;
        store = new Store(c);
        try {
            Link.version = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            throw new AssertionError(e); // this app itself
        }
    }

    synchronized Link link() throws IOException {
        if (!store.paired()) throw new IOException("not paired");
        String key = store.fingerprint() + store.key();
        if (link == null || !key.equals(linkKey)) {
            try {
                link = new Link(store.fingerprint(), store.key());
            } catch (Exception e) {
                throw new IOException(e);
            }
            linkKey = key;
        }
        return link;
    }

    Link.Route current() { return chooser.current(); }

    /** See {@link Chooser#find}. Null when the laptop can't be reached in any way. */
    Link.Route find(Link.Route failed) throws Link.Rejected { return chooser.find(failed); }

    /** After pairing: starts over, and asks the laptop about itself when it is found. */
    void forget() { chooser.forget(); }

    void improve() throws Link.Rejected { chooser.improve(); }

    /** Something changed (a network is gone): what waits on the current route should find out now, not in a minute. */
    void recheck() { stopWaiting(null); }

    private final AtomicBoolean doubting = new AtomicBoolean();

    /** A shared screen has gone quiet. If the route is only slow it stays; if it is dead, another one is found now. */
    void doubt() {
        if (!doubting.compareAndSet(false, true)) return;
        Tunnel.thread(() -> {
            try {
                Link.Route r = chooser.current();
                if (r != null && link().hello(r, r.kind == Link.Route.NEAR ? 1500 : 10_000) == null) find(r);
            } catch (IOException e) {
                // the connection in the background deals with it
            } finally {
                doubting.set(false);
            }
        });
    }

    private void stopWaiting(Link.Route except) {
        Tunnel.thread(() -> { // closing an encrypted connection may write to the network
            try {
                link().stopWaiting(except);
            } catch (IOException ignored) {
                // not paired
            }
        });
    }

    /** Opens a stream for screen sharing on a route that has just answered. It ends when a better route appears. */
    Stream stream(String nearRequest, String farRequest, String blueRequest) throws IOException {
        Link link = link();
        Link.Route r = chooser.current();
        if (r == null || link.hello(r) == null) r = find(r);
        if (r == null) throw new Link.Unreachable();
        Socket s = link.stream(r, r.kind == Link.Route.NEAR ? nearRequest : r.kind == Link.Route.FAR ? farRequest : blueRequest);
        synchronized (streams) {
            streams.removeIf(Socket::isClosed);
            streams.add(s);
        }
        return new Stream(r, s);
    }

    static final class Stream {
        final Link.Route route;
        final Socket socket;
        Stream(Link.Route route, Socket socket) { this.route = route; this.socket = socket; }
    }

    @Override public void changed(Link.Route from, Link.Route to) {
        Log.i("ClipShot", "route: " + to);
        List<Socket> old;
        synchronized (streams) {
            old = new ArrayList<>(streams);
            streams.clear();
        }
        Tunnel.thread(() -> {
            for (Socket s : old) Tunnel.shut(s); // a shared screen connects again by itself, now the better way
        });
        stopWaiting(to);
        Runnable l = listener;
        if (l != null) l.run();
    }

    private Link.Route check(Link.Route route, int readMs) throws IOException {
        Map<String, String> about = link().hello(route, readMs);
        if (about == null) return null;
        store.about(about);
        return route;
    }

    // ------------------------------------------------------------ a shared network

    @Override public List<Callable<Link.Route>> near() {
        // Every Wi-Fi this phone is on, even one without internet that Android would avoid,
        // and Android's own choice, which includes a hotspot this phone provides, and VPNs like Tailscale.
        Map<String, Link.Net> nets = new LinkedHashMap<>();
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        if (sharesSomething(manager)) nets.put("", Link.Net.DEFAULT);
        for (Network n : manager.getAllNetworks()) {
            NetworkCapabilities c = manager.getNetworkCapabilities(n);
            if (c != null && !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    && (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    || c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) {
                nets.put(n.toString(), new Bound(n));
            }
        }
        List<Callable<Link.Route>> tries = new ArrayList<>();
        for (Link.Net net : nets.values()) {
            tries.add(() -> {
                DatagramSocket socket = new DatagramSocket();
                try {
                    if (net instanceof Bound) ((Bound) net).network.bindSocket(socket);
                } catch (IOException e) {
                    socket.close();
                    throw e;
                }
                String host = Link.discover(socket, store.fingerprint(), 1200);
                return host == null ? null : direct(host, net);
            });
            for (String address : store.nearAddresses()) {
                tries.add(() -> {
                    if (vpn(address)) android.os.SystemClock.sleep(400); // the same Wi-Fi is better, if both work
                    return direct(address, net);
                });
            }
        }
        return tries;
    }

    /** False when there is only mobile data: the laptop's address in some Wi-Fi leads nowhere there, but trying costs battery. */
    private static boolean sharesSomething(ConnectivityManager manager) {
        NetworkCapabilities now = manager.getNetworkCapabilities(manager.getActiveNetwork());
        if (now != null && (!now.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                || now.hasTransport(NetworkCapabilities.TRANSPORT_VPN))) return true;
        try {
            for (NetworkInterface net : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                // Its own hotspot isn't a network to Android. Unlike those to a mobile provider, it reaches several devices.
                if (net.isUp() && !net.isLoopback() && !net.isPointToPoint() && !net.getName().startsWith("rmnet")
                        && !net.getName().startsWith("ccmni") && !net.getInterfaceAddresses().isEmpty()) return true;
            }
        } catch (IOException e) {
            return true;
        }
        return false;
    }

    private Link.Route direct(String host, Link.Net net) throws IOException {
        Link.Route found = check(new Link.Route(Link.Route.NEAR, vpn(host) ? "Tailscale" : "Wi-Fi", host, net), 3000);
        if (found != null && !vpn(host) && !found.address.equals(store.host())) store.host(found.address);
        return found;
    }

    /** 100.64.0.0/10 is what Tailscale and similar VPNs hand out. */
    private static boolean vpn(String host) { return host.matches("100\\.(6[4-9]|[7-9]\\d|1[01]\\d|12[0-7])\\..*"); }

    private static final class Bound implements Link.Net {
        final Network network;
        Bound(Network n) { network = n; }
        public HttpURLConnection open(URL url) throws IOException { return (HttpURLConnection) network.openConnection(url); }
        public Socket socket() throws IOException { return network.getSocketFactory().createSocket(); }
    }

    // ------------------------------------------------------------ relay

    @Override public Link.Route far() throws IOException {
        String url = store.relay(), room = store.room(), address;
        if (url.isEmpty()) return null;
        synchronized (this) {
            if (relay == null || !relay.matches(url, room)) {
                if (relay != null) relay.close();
                relay = new Tunnel.Relay(url, room);
            }
            address = relay.address();
        }
        return check(new Link.Route(Link.Route.FAR, "Internet", address, Link.Net.DEFAULT), 15_000);
    }

    // ------------------------------------------------------------ Bluetooth

    static BluetoothAdapter adapter(Context c) {
        BluetoothManager manager = c.getSystemService(BluetoothManager.class);
        return manager == null ? null : manager.getAdapter();
    }

    static boolean bluetoothAllowed(Context c) {
        return Build.VERSION.SDK_INT < 31
                || c.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    static Advice advice(Context c) {
        BluetoothAdapter adapter = adapter(c);
        boolean allowed = bluetoothAllowed(c), on = adapter != null && adapter.isEnabled();
        return Advice.of(adapter != null, allowed, on, allowed && on && !laptops(c, "").isEmpty());
    }

    @Override public Link.Route bluetooth() throws IOException {
        synchronized (radio) {
            Tunnel.Mux open = bluetooth;
            if (open != null && open.reuse()) {
                Link.Route r = check(over(open), 5000);
                if (r != null) return r;
                open.close();
            }
            for (BluetoothDevice laptop : laptops(context, store.bluetooth())) {
                Tunnel.Mux mux = connect(laptop);
                if (mux == null) continue;
                Link.Route r = null;
                try {
                    r = check(over(mux), 15_000); // whether it is the right laptop, the certificate tells
                    if (r != null) {
                        bluetooth = mux;
                        store.bluetooth(laptop.getAddress());
                        return r;
                    }
                } finally {
                    if (r == null) mux.close();
                }
            }
            return null;
        }
    }

    /** For pairing without Wi-Fi. Null: no computer accepted the code. Throws when none has ClipShot running. */
    Link.Paired pairOverBluetooth(String code) throws Exception {
        synchronized (radio) {
            Tunnel.Mux open = bluetooth;
            if (open != null) open.close(); // only one link fits between two devices
            boolean reached = false;
            for (BluetoothDevice laptop : laptops(context, "")) {
                Tunnel.Mux mux = connect(laptop);
                if (mux == null) continue;
                try {
                    Link.Paired paired = Link.pair(over(mux), code);
                    if (paired != null) return paired;
                    reached = true;
                } catch (IOException e) {
                    Log.i("ClipShot", "pairing over bluetooth: " + e);
                } finally {
                    mux.close();
                }
            }
            if (!reached) throw new IOException("no laptop over bluetooth");
            return null;
        }
    }

    private static Link.Route over(Tunnel.Mux mux) {
        return new Link.Route(Link.Route.BLUETOOTH, "Bluetooth", mux.address(), Link.Net.DEFAULT);
    }

    @Override public void discard(Link.Route route) {
        Tunnel.Mux mux = bluetooth;
        if (route.kind == Link.Route.BLUETOOTH && mux != null && mux.address().equals(route.address)) mux.retire();
    }

    /** Computers this phone is paired with in Android's Bluetooth settings, the known one first. */
    @SuppressLint("MissingPermission")
    private static List<BluetoothDevice> laptops(Context c, String known) {
        BluetoothAdapter adapter = adapter(c);
        List<BluetoothDevice> first = new ArrayList<>(), computers = new ArrayList<>(), unsure = new ArrayList<>();
        if (adapter == null || !bluetoothAllowed(c) || !adapter.isEnabled()) return first;
        try {
            for (BluetoothDevice d : adapter.getBondedDevices()) {
                BluetoothClass type = d.getBluetoothClass();
                int kind = type == null ? BluetoothClass.Device.Major.UNCATEGORIZED : type.getMajorDeviceClass();
                if (d.getAddress().equals(known)) first.add(d);
                else if (kind == BluetoothClass.Device.Major.COMPUTER) computers.add(d);
                else if (kind == BluetoothClass.Device.Major.UNCATEGORIZED || kind == BluetoothClass.Device.Major.MISC) unsure.add(d);
            }
        } catch (SecurityException e) {
            Log.w("ClipShot", "bluetooth not allowed", e); // taken away a moment ago
        }
        first.addAll(computers);
        first.addAll(unsure);
        return first.subList(0, Math.min(first.size(), 4));
    }

    /** Null when that computer is out of reach or has no ClipShot. */
    @SuppressLint("MissingPermission")
    private Tunnel.Mux connect(BluetoothDevice laptop) {
        BluetoothSocket socket = null;
        try {
            socket = laptop.createRfcommSocketToServiceRecord(SERVICE);
            BluetoothSocket trying = socket;
            boolean[] done = {false};
            Tunnel.thread(() -> { // connect() has no time limit of its own
                android.os.SystemClock.sleep(BLUETOOTH_CONNECT_MS);
                synchronized (done) {
                    if (!done[0]) Tunnel.shut(trying);
                }
            });
            try {
                socket.connect();
            } finally {
                synchronized (done) { done[0] = true; }
            }
            return new Tunnel.Mux(socket, socket.getInputStream(), socket.getOutputStream());
        } catch (IOException | RuntimeException e) {
            Log.i("ClipShot", "bluetooth: " + e);
            if (socket != null) Tunnel.shut(socket);
            return null;
        }
    }
}
