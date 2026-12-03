package cn.jiaoyijiancha.app;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ProviderInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;

import androidx.exifinterface.media.ExifInterface;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class OrderScreenshot {
    private static final int MAX_ENCODED_BYTES = 16 * 1024 * 1024;
    private static final int MAX_UPLOAD_BYTES = 4 * 1024 * 1024;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(
            1, 1, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1));

    public interface Callback {
        void onSuccess(OrderParser.Fields fields);
        void onError(boolean hasImage, String reason);
    }

    // Called on the activity's main thread. Let an active ML Kit task finish
    // using its bitmap, but only keep the newest incoming screenshot in the queue.
    void read(Context context, Uri uri, Callback callback) {
        Context app = context.getApplicationContext();
        worker.getQueue().clear();
        worker.execute(() -> {
            Bitmap bitmap;
            try {
                bitmap = decode(app, uri, 3072);
            } catch (IOException | RuntimeException | OutOfMemoryError e) {
                MAIN.post(() -> callback.onError(false, "unreadable"));
                return;
            }
            try {
                OrderParser.Fields fields = recognize(bitmap);
                if (fields == null) MAIN.post(() -> callback.onError(true, "noText"));
                else MAIN.post(() -> callback.onSuccess(fields));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                MAIN.post(() -> callback.onError(true, "ocr"));
            } catch (ExecutionException | RuntimeException | LinkageError | OutOfMemoryError e) {
                MAIN.post(() -> callback.onError(true, "ocr"));
            } finally {
                bitmap.recycle();
            }
        });
    }

    void close() {
        worker.getQueue().clear();
        worker.shutdown();
    }

    static Bitmap decodePreview(Context context, Uri uri) throws IOException {
        return decode(context, uri, 2048);
    }

    static final class PreparedImage {
        final String mimeType;
        final byte[] bytes;

        PreparedImage(String mimeType, byte[] bytes) {
            this.mimeType = mimeType;
            this.bytes = bytes;
        }
    }

    static PreparedImage prepareForReview(Context context, Uri uri) throws IOException {
        byte[] original = readGrantedImage(context, uri);
        BitmapFactory.Options info = imageBounds(original);
        boolean keepOriginal = original.length <= MAX_UPLOAD_BYTES
                && Math.max(info.outWidth, info.outHeight) <= 4096
                && (long) info.outWidth * info.outHeight <= 8_000_000L
                && plainImage(info.outMimeType, original);
        // Verify that the same actual bytes decode, even when uploading the original.
        Bitmap bitmap = decode(original, info, 2048);
        try {
            if (keepOriginal) return new PreparedImage(info.outMimeType, original);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            for (int quality : new int[]{88, 72}) {
                bytes.reset();
                if (bitmap.compress(Bitmap.CompressFormat.JPEG, quality, bytes)
                        && bytes.size() > 0 && bytes.size() <= MAX_UPLOAD_BYTES) {
                    return new PreparedImage("image/jpeg", bytes.toByteArray());
                }
            }
            throw new IOException("无法生成识图所需的截图");
        } finally {
            bitmap.recycle();
        }
    }

    // Preserve ordinary static screenshot files byte-for-byte. Re-encode files
    // with auxiliary text, thumbnails, animation, EXIF or trailing data so only
    // the displayed image is sent.
    static boolean plainImage(String mimeType, byte[] bytes) {
        int length = bytes.length;
        if ("image/jpeg".equals(mimeType)) {
            if (length < 4 || bytes[length - 2] != (byte) 0xff || bytes[length - 1] != (byte) 0xd9) return false;
            for (int i = 2; i < length - 2; i++) {
                if (bytes[i] != (byte) 0xff) continue;
                int marker = bytes[i + 1] & 0xff;
                if (marker == 0xd8 || marker == 0xd9 || marker == 0xfe || (marker >= 0xe1 && marker <= 0xef)) return false;
                if (marker == 0xe0 && (i + 3 >= length || bytes[i + 2] != 0 || bytes[i + 3] != 16)) return false;
            }
            return true;
        }
        boolean png = "image/png".equals(mimeType);
        if (!png && !"image/webp".equals(mimeType)) return false;
        ByteBuffer data = ByteBuffer.wrap(bytes).order(png ? ByteOrder.BIG_ENDIAN : ByteOrder.LITTLE_ENDIAN);
        if (!png && (length < 20 || data.getInt(4) != length - 8)) return false;
        int pos = png ? 8 : 12;
        boolean hasPixels = false;
        while (pos <= length - (png ? 12 : 8)) {
            int size = data.getInt(png ? pos : pos + 4);
            long next = (long) pos + size + (png ? 12 : 8 + (size & 1));
            if (size < 0 || next > length) return false;
            String chunk = new String(bytes, png ? pos + 4 : pos, 4, StandardCharsets.US_ASCII);
            if (png) {
                switch (chunk) {
                    case "IDAT": hasPixels = true; break;
                    case "IEND": return hasPixels && size == 0 && next == length;
                    case "IHDR": case "PLTE": case "tRNS": case "sRGB":
                    case "gAMA": case "cHRM": case "pHYs": break;
                    default: return false;
                }
            } else {
                switch (chunk) {
                    case "VP8 ": case "VP8L": if (hasPixels) return false; hasPixels = true; break;
                    case "VP8X": if (size != 10 || (bytes[pos + 8] & ~0x10) != 0) return false; break;
                    case "ALPH": break;
                    default: return false;
                }
            }
            pos = (int) next;
        }
        return !png && hasPixels && pos == length;
    }

    private static Bitmap decode(Context context, Uri uri, int maxEdge) throws IOException {
        byte[] bytes = readGrantedImage(context, uri);
        return decode(bytes, imageBounds(bytes), maxEdge);
    }

    private static byte[] readGrantedImage(Context context, Uri uri) throws IOException {
        if (uri == null || !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())
                || uri.getAuthority() == null) {
            throw new IOException("请选择共享的图片");
        }
        // The exported activity must not read a provider using the app's own
        // privileges. Check the granted URI again when opening the preview.
        context.enforceUriPermission(uri, Process.myPid(), Process.myUid(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION, "共享图片读取权限已失效");
        String authority = uri.getAuthority();
        ProviderInfo provider = context.getPackageManager().resolveContentProvider(
                authority.substring(authority.lastIndexOf('@') + 1), 0);
        if (provider != null && provider.applicationInfo.uid == Process.myUid()) {
            throw new IOException("请选择外部共享的图片");
        }
        return readImage(context.getContentResolver(), uri);
    }

    private static BitmapFactory.Options imageBounds(byte[] bytes) throws IOException {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        if (options.outWidth <= 0 || options.outHeight <= 0
                || (long) options.outWidth * options.outHeight > 120_000_000L) {
            throw new IOException("图片尺寸无效或过大");
        }
        return options;
    }

    private static Bitmap decode(byte[] bytes, BitmapFactory.Options options, int maxEdge) throws IOException {
        options.inSampleSize = 1;
        int edge = Math.max(options.outWidth, options.outHeight);
        while (edge >= 2L * maxEdge * options.inSampleSize
                || (long) options.outWidth * options.outHeight
                   > 5_000_000L * options.inSampleSize * options.inSampleSize) {
            options.inSampleSize *= 2;
        }
        options.inJustDecodeBounds = false;
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        if (decoded == null) throw new IOException("无法读取图片");
        Matrix orientation = new Matrix();
        try {
            ExifInterface exif = new ExifInterface(new ByteArrayInputStream(bytes));
            if (exif.isFlipped()) orientation.setScale(-1, 1);
            orientation.postRotate(exif.getRotationDegrees());
        } catch (IOException | RuntimeException ignored) {
            // Some screenshot formats contain no EXIF metadata.
        }
        int decodedEdge = Math.max(decoded.getWidth(), decoded.getHeight());
        if (decodedEdge > maxEdge) {
            float scale = (float) maxEdge / decodedEdge;
            orientation.postScale(scale, scale);
        }
        if (orientation.isIdentity()) return decoded;
        Bitmap upright = Bitmap.createBitmap(decoded, 0, 0, decoded.getWidth(),
                decoded.getHeight(), orientation, true);
        if (upright != decoded) decoded.recycle();
        return upright;
    }

    private static byte[] readImage(ContentResolver resolver, Uri uri) throws IOException {
        // The same bounded bytes are inspected and decoded even for a non-seekable provider.
        try (InputStream input = resolver.openInputStream(uri)) {
            if (input == null) throw new IOException("共享图片不可用");
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[16 * 1024];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (output.size() + count > MAX_ENCODED_BYTES) throw new IOException("图片文件过大");
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        }
    }

    private static OrderParser.Fields recognize(Bitmap bitmap)
            throws ExecutionException, InterruptedException {
        TextRecognizer recognizer = TextRecognition.getClient(
                new ChineseTextRecognizerOptions.Builder().build());
        try {
            Text result = Tasks.await(recognizer.process(InputImage.fromBitmap(bitmap, 0)));
            List<OrderParser.OcrLine> lines = new ArrayList<>();
            for (Text.TextBlock block : result.getTextBlocks()) {
                for (Text.Line line : block.getLines()) {
                    String text = line.getText();
                    if (text.trim().isEmpty()) continue;
                    Rect bounds = line.getBoundingBox();
                    lines.add(bounds == null ? new OrderParser.OcrLine(text)
                            : new OrderParser.OcrLine(text, bounds.left, bounds.top, bounds.right, bounds.bottom));
                }
            }
            return lines.isEmpty() ? null : OrderParser.parseLines(lines);
        } finally {
            recognizer.close();
        }
    }

}
