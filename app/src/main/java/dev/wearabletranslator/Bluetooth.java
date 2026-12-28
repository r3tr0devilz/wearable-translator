package dev.wearabletranslator;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Connects phones that were paired in Android's own settings. Android encrypts the connection.
 * The permission is asked for before any of this is used.
 */
@SuppressLint("MissingPermission")
final class Bluetooth {
    private static final UUID SERVICE = UUID.fromString("6b8f3c0e-52f1-4c7e-9a55-2f1d7c0a9e41");
    private static final Set<Integer> NOT_PHONES = Set.of(BluetoothClass.Device.Major.AUDIO_VIDEO,
            BluetoothClass.Device.Major.WEARABLE, BluetoothClass.Device.Major.PERIPHERAL,
            BluetoothClass.Device.Major.IMAGING, BluetoothClass.Device.Major.TOY,
            BluetoothClass.Device.Major.HEALTH);

    record Phone(String name, String address) {}

    private final BluetoothAdapter adapter;

    Bluetooth(Context context) {
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        adapter = manager == null ? null : manager.getAdapter();
    }

    boolean on() {
        return adapter != null && adapter.isEnabled();
    }

    String name() {
        String name = adapter == null ? null : adapter.getName();
        return name == null ? "Phone" : name;
    }

    /** Paired devices that could be phones. */
    List<Phone> paired() {
        List<Phone> phones = new ArrayList<>();
        if (!on()) return phones;
        for (BluetoothDevice d : adapter.getBondedDevices()) {
            BluetoothClass kind = d.getBluetoothClass();
            if (kind != null && NOT_PHONES.contains(kind.getMajorDeviceClass())) continue;
            phones.add(new Phone(d.getName() == null ? d.getAddress() : d.getName(), d.getAddress()));
        }
        return phones;
    }

    /** Accepts phones until closed. */
    Closeable host(Consumer<Room.Link> onPhone, Runnable onEnded) throws IOException {
        if (!on()) throw new IOException("Turn on Bluetooth first");
        BluetoothServerSocket door = adapter.listenUsingRfcommWithServiceRecord("Translator", SERVICE);
        new Thread(() -> {
            try {
                while (true) onPhone.accept(new SocketLink(door.accept()));
            } catch (IOException e) {
                onEnded.run();
            }
        }, "bluetooth").start();
        return door;
    }

    /** Takes a few seconds, so not on the main thread. */
    Room.Link join(String address) throws IOException {
        if (!on()) throw new IOException("Turn on Bluetooth first");
        BluetoothSocket socket = adapter.getRemoteDevice(address).createRfcommSocketToServiceRecord(SERVICE);
        try {
            socket.connect();
            return new SocketLink(socket);
        } catch (IOException e) {
            socket.close();
            throw new IOException("Could not reach that phone. Is it nearby and waiting in this app?", e);
        }
    }

    private record SocketLink(BluetoothSocket socket) implements Room.Link {
        @Override public InputStream input() throws IOException { return socket.getInputStream(); }
        @Override public OutputStream output() throws IOException { return socket.getOutputStream(); }
        @Override public void close() throws IOException { socket.close(); }
    }
}
