package dev.vpslink;

import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowNetwork;
import org.robolectric.shadows.ShadowNetworkCapabilities;

import static android.net.NetworkCapabilities.*;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30)
public final class UplinkTest {
    private final AtomicInteger changes = new AtomicInteger();
    private final Uplink tracker = new Uplink(changes::incrementAndGet);
    private final Network wifi = ShadowNetwork.newInstance(100);
    private final Network cell = ShadowNetwork.newInstance(101);

    @Test public void physicalRequestCannotFollowItsOwnVpnOrAnImsNetwork() {
        NetworkRequest request = Uplink.physicalInternet();
        NetworkCapabilities caps = ShadowNetworkCapabilities.newInstance();
        shadowOf(caps).addTransportType(TRANSPORT_CELLULAR);
        shadowOf(caps).addCapability(NET_CAPABILITY_NOT_RESTRICTED);
        shadowOf(caps).addCapability(NET_CAPABILITY_TRUSTED);
        shadowOf(caps).addCapability(NET_CAPABILITY_NOT_VPN);
        assertFalse(request.canBeSatisfiedBy(caps));
        shadowOf(caps).addCapability(NET_CAPABILITY_INTERNET);
        assertTrue(request.canBeSatisfiedBy(caps));
        shadowOf(caps).removeTransportType(TRANSPORT_CELLULAR);
        shadowOf(caps).addTransportType(TRANSPORT_WIFI);
        assertTrue(request.canBeSatisfiedBy(caps));
        // A VPN can also advertise its underlying Wi-Fi transport.
        shadowOf(caps).addTransportType(TRANSPORT_VPN);
        shadowOf(caps).removeCapability(NET_CAPABILITY_NOT_VPN);
        assertFalse(request.canBeSatisfiedBy(caps));
    }

    private void available(Network network, int transport) {
        tracker.onAvailable(network);
        capabilities(network, transport);
    }

    private void capabilities(Network network, int transport) {
        NetworkCapabilities caps = ShadowNetworkCapabilities.newInstance();
        shadowOf(caps).addTransportType(transport);
        shadowOf(caps).addCapability(NET_CAPABILITY_INTERNET);
        tracker.onCapabilitiesChanged(network, caps);
    }

    private void verify(long generation, Network network) throws Exception {
        Uplink.Path p = tracker.path;
        assertEquals(generation, changes.get());
        assertEquals(generation, p.generation);
        assertEquals(network, p.network);
        assertEquals(network == null, p.offline);
        assertArrayEquals(network == null ? new Network[0] : new Network[]{network}, p.underlying());
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        p.write(new DataOutputStream(wire));
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(wire.toByteArray()))) {
            assertEquals(generation, in.readLong());
            assertEquals(network == null ? -1L : network.getNetworkHandle(), in.readLong());
            assertEquals(-1, in.read());
        }
    }

    @Test public void wifiToCellularIgnoresOldCallbacksAndDuplicates() throws Exception {
        available(wifi, TRANSPORT_WIFI);
        assertEquals("Wi-Fi", tracker.path.name);
        available(cell, TRANSPORT_CELLULAR);
        tracker.onLost(wifi);
        capabilities(wifi, TRANSPORT_WIFI);
        capabilities(cell, TRANSPORT_CELLULAR);
        assertEquals("移动数据", tracker.path.name);
        verify(2, cell);
        available(wifi, TRANSPORT_WIFI);
        verify(3, wifi);
    }

    @Test public void airplaneModeAndRecoveryKeepNewGeneration() throws Exception {
        available(cell, TRANSPORT_CELLULAR);
        tracker.onLost(cell);
        verify(2, null);
        capabilities(cell, TRANSPORT_CELLULAR);
        verify(2, null);
        available(cell, TRANSPORT_CELLULAR);
        verify(3, cell);
    }

    @Test public void validationDoesNotReconnectOrOverwriteNewerNetwork() throws Exception {
        available(wifi, TRANSPORT_WIFI);
        assertEquals(Uplink.Validation.UNCONFIRMED, tracker.validation);
        NetworkCapabilities caps = ShadowNetworkCapabilities.newInstance();
        shadowOf(caps).addTransportType(TRANSPORT_WIFI);
        shadowOf(caps).addCapability(NET_CAPABILITY_INTERNET);
        shadowOf(caps).addCapability(NET_CAPABILITY_VALIDATED);
        tracker.onCapabilitiesChanged(wifi, caps);
        assertEquals(Uplink.Validation.VALIDATED, tracker.validation);
        verify(1, wifi);
        available(cell, TRANSPORT_CELLULAR);
        tracker.onCapabilitiesChanged(wifi, caps);
        assertEquals(Uplink.Validation.UNCONFIRMED, tracker.validation);
        verify(2, cell);
        tracker.onLost(cell);
        assertEquals(Uplink.Validation.UNKNOWN, tracker.validation);
    }

    @Test public void neverBindToVpnOrReactAfterClose() throws Exception {
        available(wifi, TRANSPORT_WIFI);
        available(ShadowNetwork.newInstance(200), TRANSPORT_VPN);
        verify(1, wifi);
        tracker.close();
        tracker.onLost(wifi);
        available(cell, TRANSPORT_CELLULAR);
        verify(1, wifi);
    }

    @Test public void sendsChangesImmediatelyAndDiscardsSupersededChecks() throws Exception {
        CountDownLatch first = new CountDownLatch(1), resume = new CountDownLatch(1);
        CountDownLatch frames = new CountDownLatch(3);
        ByteArrayOutputStream wire = new ByteArrayOutputStream() {
            @Override public void flush() throws IOException {
                first.countDown();
                try {
                    if (!resume.await(3, TimeUnit.SECONDS)) throw new IOException();
                } catch (InterruptedException e) { throw new IOException(e); }
                frames.countDown();
            }
        };
        AtomicInteger failures = new AtomicInteger();
        Uplink.Commands commands = tracker.new Commands(new DataOutputStream(wire), failures::incrementAndGet);
        try {
            available(wifi, TRANSPORT_WIFI);
            commands.changed();
            assertTrue(first.await(3, TimeUnit.SECONDS)); // No heartbeat or incoming message.
            commands.check();
            tracker.onLost(wifi);
            commands.changed();
            commands.check();
            available(cell, TRANSPORT_CELLULAR);
            commands.changed();
            commands.check();
            resume.countDown();
            assertTrue(frames.await(3, TimeUnit.SECONDS));
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(wire.toByteArray()))) {
                assertEquals(1, in.readLong());
                assertEquals(wifi.getNetworkHandle(), in.readLong());
                assertEquals(3, in.readLong());
                assertEquals(cell.getNetworkHandle(), in.readLong());
                assertEquals(-1, in.readLong());
                assertEquals(3, in.readLong());
                assertEquals(-1, in.read());
            }
            assertEquals(0, failures.get());
        } finally {
            resume.countDown();
            commands.close();
        }
    }

    @Test public void brokenControlChannelStopsAfterOneError() throws Exception {
        CountDownLatch broken = new CountDownLatch(1);
        AtomicInteger writes = new AtomicInteger();
        OutputStream wire = new OutputStream() {
            @Override public void write(int value) throws IOException {
                writes.incrementAndGet();
                throw new IOException();
            }
        };
        Uplink.Commands commands = tracker.new Commands(new DataOutputStream(wire), broken::countDown);
        try {
            available(cell, TRANSPORT_CELLULAR);
            commands.changed();
            commands.check();
            assertTrue(broken.await(3, TimeUnit.SECONDS));
            commands.changed();
            assertEquals(1, writes.get());
        } finally { commands.close(); }
    }
}
