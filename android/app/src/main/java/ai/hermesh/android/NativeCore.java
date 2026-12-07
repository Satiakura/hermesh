package ai.hermesh.android;

import java.nio.charset.StandardCharsets;

/**
 * Direct, in-process access to the embedded Hermesh owner. Its streams and
 * unary calls may block and must always be consumed away from the main thread.
 */
final class NativeCore {
    static {
        System.loadLibrary("hermeshcore");
    }

    private NativeCore() {}

    static final class RpcException extends Exception {
        final String code;

        // JNI passes ordinary UTF-8 so supplementary Unicode is preserved.
        private RpcException(byte[] code, byte[] message) {
            super(new String(message, StandardCharsets.UTF_8));
            this.code = new String(code, StandardCharsets.UTF_8);
        }
    }

    static void start(String dataDir) throws RpcException {
        startNative(utf8(dataDir));
    }

    static native void resume();
    static native void pause();
    static native void networkChanged();
    static native void pathChanged();
    static native void setCellularOnly(boolean cellularOnly);

    static byte[] unary(String procedure, byte[] request, int timeoutMs) throws RpcException {
        return unaryNative(utf8(procedure), request, timeoutMs);
    }

    static long openStream(String procedure, byte[] request) throws RpcException {
        return openStreamNative(utf8(procedure), request);
    }

    /** Returns a JSON message or null when the server closes the stream. */
    static native byte[] nextFrame(long id) throws RpcException;
    static native void closeStream(long id);

    static long openScreen(String ownerId, String machineId) throws RpcException {
        return openScreen(ownerId, machineId, false);
    }

    static long openScreen(String ownerId, String machineId, boolean interactive) throws RpcException {
        return openScreenNative(utf8(ownerId), utf8(machineId), interactive);
    }

    /** One packet: an ASCII kind byte followed by payload; null at end of stream. */
    static native byte[] nextScreenPacket(long id) throws RpcException;
    static native void closeScreen(long id);
    static native void requestScreenKeyframe(long id);
    static native void setScreenInputActive(long id, boolean active);
    static native boolean sendScreenInput(long id, byte[] request);

    static byte[] signingBody(String type, byte[] body) throws RpcException {
        return signingBodyNative(utf8(type), body);
    }

    static native byte[] noticePublicKey(byte[] privateKey) throws RpcException;
    static native byte[] openNotice(byte[] privateKey, byte[] envelope) throws RpcException;

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static native void startNative(byte[] dataDir) throws RpcException;
    private static native byte[] unaryNative(byte[] procedure, byte[] request, int timeoutMs)
            throws RpcException;
    private static native long openStreamNative(byte[] procedure, byte[] request)
            throws RpcException;
    private static native long openScreenNative(byte[] ownerId, byte[] machineId, boolean interactive) throws RpcException;
    private static native byte[] signingBodyNative(byte[] type, byte[] body) throws RpcException;
}
