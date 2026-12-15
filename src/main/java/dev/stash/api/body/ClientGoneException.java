package dev.stash.api.body;

import org.eclipse.jetty.io.QuietException;

import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * The client hung up or stalled: reading its request body or writing our reply failed.
 * Normal life (a phone loses Wi-Fi), not a server fault, so it is logged quietly and not answered.
 *
 * <p>The label is put on where the failure happens, by wrapping only the streams that face the client.
 * A disk error never passes through these wrappers, so it stays a plain IOException: our fault.
 * It extends IOException so LocalStore's cleanup treats it like any other failed upload.
 * It is a Jetty QuietException, so Jetty doesn't log its own warning when the failed request is closed.
 */
public final class ClientGoneException extends IOException implements QuietException {

    private ClientGoneException(IOException cause) {
        super(cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage(), cause);
    }

    /** The request body: any read failure means the client is gone. */
    public static InputStream watch(InputStream fromClient) {
        return new FilterInputStream(fromClient) {
            @Override
            public int read() throws IOException {
                try {
                    return in.read();
                } catch (IOException e) {
                    throw new ClientGoneException(e);
                }
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                try {
                    return in.read(b, off, len);
                } catch (IOException e) {
                    throw new ClientGoneException(e);
                }
            }
        };
    }

    /** The reply body: any write failure means the client is gone. */
    public static OutputStream watch(OutputStream toClient) {
        return new FilterOutputStream(toClient) {
            @Override
            public void write(int b) throws IOException {
                try {
                    out.write(b);
                } catch (IOException e) {
                    throw new ClientGoneException(e);
                }
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                try {
                    out.write(b, off, len);
                } catch (IOException e) {
                    throw new ClientGoneException(e);
                }
            }

            @Override
            public void flush() throws IOException {
                try {
                    out.flush();
                } catch (IOException e) {
                    throw new ClientGoneException(e);
                }
            }

            @Override
            public void close() throws IOException {
                try {
                    out.close();
                } catch (IOException e) {
                    throw new ClientGoneException(e);
                }
            }
        };
    }
}
