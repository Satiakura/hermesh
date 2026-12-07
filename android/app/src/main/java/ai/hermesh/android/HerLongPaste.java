package ai.hermesh.android;

import android.content.ClipData;
import android.icu.text.BreakIterator;
import android.text.Editable;
import android.view.ContentInfo;
import android.view.inputmethod.BaseInputConnection;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** The iPhone composer thresholds, applied only to an explicit Android clipboard Paste. */
final class HerLongPaste {
    static final String NAME = "pasted-text.txt";
    static final int FILE_OVER = 5_000, TEXT_MAX = 20_000, MAX_BYTES = 1024 * 1024;

    record Words(String text, byte[] bytes, int count) {}

    static Words words(ContentInfo content, String replaced) {
        if (content.getSource() != ContentInfo.SOURCE_CLIPBOARD) return null;
        ClipData clip = content.getClip();
        if (clip.getItemCount() != 1) return null;
        ClipData.Item item = clip.getItemAt(0);
        CharSequence chars = item.getText();
        if (chars == null || chars.length() <= FILE_OVER || chars.length() > MAX_BYTES
                || item.getUri() != null || item.getIntent() != null
                || item.getHtmlText() != null && (content.getFlags() & ContentInfo.FLAG_CONVERT_TO_PLAIN_TEXT) == 0)
            return null;
        String text = chars.toString();
        try {
            ByteBuffer utf8 = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(text));
            if (utf8.remaining() > MAX_BYTES
                    || utf8.remaining() - replaced.getBytes(StandardCharsets.UTF_8).length <= FILE_OVER) return null;
            BreakIterator graphemes = BreakIterator.getCharacterInstance(Locale.ROOT);
            graphemes.setText(text);
            int count = 0;
            for (int end = graphemes.first(); (end = graphemes.next()) != BreakIterator.DONE; ) count++;
            if (count <= FILE_OVER) return null;
            byte[] bytes = new byte[utf8.remaining()];
            utf8.get(bytes);
            return new Words(text, bytes, count);
        } catch (CharacterCodingException malformed) {
            return null;
        }
    }

    static boolean composing(Editable editor) {
        return BaseInputConnection.getComposingSpanStart(editor) >= 0;
    }

    static boolean canRestore(HerAttachmentDraft.Item item) {
        return item.pasted() > FILE_OVER && item.pasted() <= TEXT_MAX && item.size() <= MAX_BYTES;
    }

    private HerLongPaste() {}
}
