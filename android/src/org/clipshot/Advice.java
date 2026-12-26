package org.clipshot;

/** What helps most when the laptop can't be reached. {@code button} is null when there is nothing to tap. */
enum Advice {
    BLUETOOTH_OFF("Turn on Bluetooth, and it works without Wi-Fi.", "Turn on Bluetooth"),
    BLUETOOTH_NOT_ALLOWED("Allow Bluetooth, and it works without Wi-Fi.", "Allow Bluetooth"),
    NOT_PAIRED("Pair phone and laptop once in Bluetooth settings, and it works without Wi-Fi.", "Open Bluetooth settings"),
    OUT_OF_REACH("Is it switched on, and nearby or on the same Wi-Fi?", null);

    final String detail, button;
    Advice(String detail, String button) { this.detail = detail; this.button = button; }

    /** {@code has}: this phone has Bluetooth. {@code paired}: with a computer, in Android's Bluetooth settings. */
    static Advice of(boolean has, boolean allowed, boolean on, boolean paired) {
        if (!has) return OUT_OF_REACH;
        if (!allowed) return BLUETOOTH_NOT_ALLOWED; // without it, Android doesn't even tell what is paired
        if (!on) return BLUETOOTH_OFF;
        return paired ? OUT_OF_REACH : NOT_PAIRED;
    }
}
