// SPDX-License-Identifier: Apache-2.0
package org.agentos.hardware;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * USB serial through the Android USB host API. The broker claims the device's interfaces with
 * `force = true`, which detaches the kernel `cdc_acm` driver, and then speaks CDC-ACM itself; no
 * `/dev/ttyACM*` node and no new device-node SELinux rule are involved.
 */
public final class Serial {
    private Serial() {}

    public static final String DRIVER_CDC_ACM = "cdc-acm";
    public static final String DRIVER_CH34X = "ch34x";
    public static final String DRIVER_CP210X = "cp210x";
    public static final String DRIVER_FTDI = "ftdi";

    public static final int CLASS_COMM = 0x02;
    public static final int CLASS_CDC_DATA = 0x0A;
    public static final int SET_LINE_CODING = 0x20;
    public static final int SET_CONTROL_LINE_STATE = 0x22;
    public static final int REQUEST_TYPE_CLASS_INTERFACE_OUT = 0x21;
    public static final int MIN_BAUD = 300;
    public static final int MAX_BAUD = 6_000_000;
    public static final int MAX_SAFE_STOP_BYTES = 256;

    /** Vendor-protocol chips need their own driver (P1). The WCH CH343 (1A86:55D3) presents standard CDC-ACM. */
    static final Map<String, String> VENDOR = new HashMap<>();
    static {
        VENDOR.put(key(0x1A86, 0x7523), DRIVER_CH34X);
        VENDOR.put(key(0x1A86, 0x5523), DRIVER_CH34X);
        VENDOR.put(key(0x10C4, 0xEA60), DRIVER_CP210X);
        VENDOR.put(key(0x10C4, 0xEA70), DRIVER_CP210X);
        VENDOR.put(key(0x0403, 0x6001), DRIVER_FTDI);
        VENDOR.put(key(0x0403, 0x6010), DRIVER_FTDI);
        VENDOR.put(key(0x0403, 0x6011), DRIVER_FTDI);
        VENDOR.put(key(0x0403, 0x6014), DRIVER_FTDI);
        VENDOR.put(key(0x0403, 0x6015), DRIVER_FTDI);
    }

    static String key(int vendorId, int productId) {
        return String.format("%04x:%04x", vendorId, productId);
    }

    /** Which driver serves a device, from its IDs and interface classes; null when it is not a serial device. */
    public static String driverFor(int vendorId, int productId, List<Integer> interfaceClasses) {
        String vendor = VENDOR.get(key(vendorId, productId));
        if (vendor != null) return vendor;
        if (interfaceClasses.contains(CLASS_COMM) && interfaceClasses.contains(CLASS_CDC_DATA)) return DRIVER_CDC_ACM;
        return null;
    }

    /** CDC PSTN line coding: dwDTERate (LE), bCharFormat 0 = 1 stop bit, bParityType 0 = none, bDataBits 8. */
    public static byte[] lineCoding(int baud) throws HardwareError {
        if (baud < MIN_BAUD || baud > MAX_BAUD) throw new HardwareError(HardwareError.INVALID_ARGUMENT, "baud " + baud);
        return new byte[] {(byte) baud, (byte) (baud >>> 8), (byte) (baud >>> 16), (byte) (baud >>> 24), 0, 0, 8};
    }

    public static byte[] hex(String text) throws HardwareError {
        String clean = text == null ? "" : text.replace(" ", "");
        if (clean.isEmpty() || clean.length() % 2 != 0 || clean.length() / 2 > MAX_SAFE_STOP_BYTES || !clean.matches("[0-9A-Fa-f]+")) {
            throw new HardwareError(HardwareError.INVALID_ARGUMENT, "hex must be 1-" + MAX_SAFE_STOP_BYTES + " bytes");
        }
        byte[] out = new byte[clean.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(clean.substring(i * 2, i * 2 + 2), 16);
        return out;
    }

    /** UsbDeviceConnection as the CDC-ACM driver uses it. */
    public interface UsbTransport {
        boolean claimInterface(int iface, boolean force);

        int controlTransfer(int requestType, int request, int value, int index, byte[] data, int timeoutMs);

        int bulkOut(byte[] data, int timeoutMs);

        int bulkIn(byte[] buffer, int timeoutMs);

        void close();
    }

    public interface Port {
        void write(byte[] data) throws HardwareError;

        int read(byte[] buffer, int timeoutMs) throws HardwareError;

        void close();
    }

    /** A CDC-ACM port: claim both interfaces (detaching `cdc_acm`), set line coding, raise DTR and RTS. */
    public static Port openCdcAcm(UsbTransport usb, int controlInterface, int dataInterface, int baud) throws HardwareError {
        byte[] coding = lineCoding(baud);
        if (!usb.claimInterface(controlInterface, true) || !usb.claimInterface(dataInterface, true)) {
            usb.close();
            throw new HardwareError(HardwareError.RESOURCE_BUSY, "could not claim the serial interfaces");
        }
        if (usb.controlTransfer(REQUEST_TYPE_CLASS_INTERFACE_OUT, SET_LINE_CODING, 0, controlInterface, coding, 1000) != coding.length
                || usb.controlTransfer(REQUEST_TYPE_CLASS_INTERFACE_OUT, SET_CONTROL_LINE_STATE, 0x03, controlInterface, null, 1000) < 0) {
            usb.close();
            throw new HardwareError(HardwareError.IO_ERROR, "the device rejected line settings");
        }
        return new Port() {
            @Override public void write(byte[] data) throws HardwareError {
                int sent = usb.bulkOut(data, 1000);
                if (sent != data.length) throw new HardwareError(HardwareError.IO_ERROR, "short write " + sent + "/" + data.length);
            }

            @Override public int read(byte[] buffer, int timeoutMs) throws HardwareError {
                int got = usb.bulkIn(buffer, timeoutMs);
                if (got < 0) return 0;
                return got;
            }

            @Override public void close() {
                usb.close();
            }
        };
    }
}
