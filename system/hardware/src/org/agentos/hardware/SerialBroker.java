// SPDX-License-Identifier: Apache-2.0
package org.agentos.hardware;

import java.util.HashMap;
import java.util.Map;

/**
 * Serial ports behind leases. Opening a port registers its safe-stop frame; when the lease is closed,
 * expires or is emergency-stopped, the broker writes that frame and closes the port, whatever state the
 * controlling process is in.
 */
public final class SerialBroker {
    /** Opens the port for a device key such as `usb:1a86:55d3:<serial>`. On device: UsbManager + Serial.openCdcAcm. */
    public interface Opener {
        Serial.Port open(String device, int baud) throws HardwareError;
    }

    private final Leases leases;
    private final AccessGate gate;
    private final Opener opener;
    private final Map<String, Serial.Port> ports = new HashMap<>();

    public SerialBroker(Leases leases, AccessGate gate, Opener opener) {
        this.leases = leases;
        this.gate = gate;
        this.opener = opener;
    }

    public String open(int uid, String device, int baud, long ttlMs, String safeStopHex) throws HardwareError {
        gate.require(uid, AccessGate.SCOPE_PERIPHERAL_IO);
        byte[] safeStop = Serial.hex(safeStopHex);
        Serial.lineCoding(baud);
        Serial.Port port = opener.open(device, baud);
        Leases.Lease lease;
        try {
            lease = leases.open(Leases.KIND_SERIAL, device, uid, true, ttlMs, () -> {
                synchronized (ports) {
                    ports.values().remove(port);
                }
                try {
                    port.write(safeStop);
                } finally {
                    port.close();
                }
            });
        } catch (HardwareError refused) {
            port.close();
            throw refused;
        }
        synchronized (ports) {
            ports.put(lease.id, port);
        }
        return lease.id;
    }

    public void write(int uid, String leaseId, byte[] data) throws HardwareError {
        leases.require(leaseId, uid);
        Serial.Port port;
        synchronized (ports) {
            port = ports.get(leaseId);
        }
        if (port == null) throw new HardwareError(HardwareError.LEASE_NOT_FOUND, leaseId);
        port.write(data);
    }

    /** Closing runs the safe stop too; a lease the watchdog already expired is reported as not found. */
    public void close(int uid, String leaseId) throws HardwareError {
        if (!leases.owns(leaseId, uid)) throw new HardwareError(HardwareError.LEASE_NOT_FOUND, leaseId);
        leases.close(leaseId);
    }
}
