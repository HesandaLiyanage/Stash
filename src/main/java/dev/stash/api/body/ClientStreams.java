package dev.stash.api.body;

import dev.stash.api.error.ClientGoneException;

import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Wraps the two streams that face the client, so their failures get the meaning "the client is gone".
 * This is where the meaning is given: later, a plain IOException can't tell a hang-up from a disk error.
 */
public final class ClientStreams {

    private ClientStreams() {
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
