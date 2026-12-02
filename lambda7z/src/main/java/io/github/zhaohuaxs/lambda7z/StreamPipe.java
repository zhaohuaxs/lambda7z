package io.github.zhaohuaxs.lambda7z;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * native → Java 的单向数据通道：native 侧是 {@link OutputStream}，调用方拿到
 * {@link InputStream}。
 *
 * <p>用有界队列做背压（4 个块），所以解一个 500 MB 的条目也只占几百 KB 内存——
 * 这是"流式"与"先全部读进 byte[]"的区别。
 *
 * <p>读端 {@code close()} 之后生产者下次写入会抛 {@link IOException}，native 侧的
 * 回调返回 false，引擎停止。
 */
final class StreamPipe extends OutputStream {

    /** 哨兵：入队即表示没有更多数据。不会是合法的 chunk（write 会拒绝 len <= 0）。 */
    private static final byte[] END = new byte[0];

    private final BlockingQueue<byte[]> queue;

    private volatile Throwable failure;

    private volatile boolean abandoned;

    StreamPipe(int capacity) {
        this.queue = new ArrayBlockingQueue<>(capacity);
    }

    @Override
    public void write(int b) throws IOException {
        write(new byte[]{(byte) b}, 0, 1);
    }

    @Override
    public void write(byte[] data, int offset, int length) throws IOException {
        if (length <= 0) {
            return;
        }
        if (abandoned) {
            throw new IOException("stream closed by reader");
        }
        // native 侧复用同一块缓冲区，必须拷贝；队列持有的是这一份拷贝的所有权。
        byte[] chunk = new byte[length];
        System.arraycopy(data, offset, chunk, 0, length);
        try {
            queue.put(chunk);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while feeding entry data", interrupted);
        }
    }

    @Override
    public void close() {
        if (abandoned) {
            return;
        }
        try {
            queue.put(END);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** 生产侧失败：让读端在读完已入队数据后抛错，而不是拿到静默的 EOF。 */
    void fail(Throwable error) {
        failure = error;
        close();
    }

    InputStream reader() {
        return new Reader();
    }

    private final class Reader extends InputStream {

        private byte[] current = END;

        private int position;

        private boolean finished;

        @Override
        public int read() throws IOException {
            if (!advance()) {
                return -1;
            }
            return current[position++] & 0xFF;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            if (!advance()) {
                return -1;
            }
            int count = Math.min(length, current.length - position);
            System.arraycopy(current, position, buffer, offset, count);
            position += count;
            return count;
        }

        private boolean advance() throws IOException {
            while (position >= current.length) {
                if (finished) {
                    return false;
                }
                byte[] next;
                try {
                    next = queue.take();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted while reading entry data", interrupted);
                }
                if (next == END) {
                    finished = true;
                    Throwable error = failure;
                    if (error != null) {
                        // 保真：密码错、条目不存在这些要原类型抛出去，否则调用方只能
                        // 看到 IOException，和"磁盘满了"混在一起。
                        if (error instanceof Lambda7zException) {
                            throw (Lambda7zException) error;
                        }
                        throw new IOException("entry extraction failed: " + error.getMessage(), error);
                    }
                    return false;
                }
                current = next;
                position = 0;
            }
            return true;
        }

        @Override
        public int available() {
            return Math.max(0, current.length - position);
        }

        @Override
        public void close() {
            // 让生产者下次写入时失败，避免它永远阻塞在队列上。
            abandoned = true;
            queue.clear();
            finished = true;
        }
    }
}
