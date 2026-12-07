package ai.hermesh.android;

import org.json.JSONObject;

final class HerMemoryPagesTests {
    public static void main(String[] args) throws Exception { run(); }

    static void run() throws Exception {
        String name = "每周纪要.md";
        String text = "# Notes\n[Link label](https://example.invalid)\n";
        JSONObject page = new JSONObject().put("name", name).put("text", text);
        require(HerMemoryPages.canPreview(name) && text.equals(HerMemoryPages.previewText(name, page)),
                "preview preserves selected text, including link markup as plain text");
        for (String rejected : new String[]{"../page.md", "C:\\secret.md", "a:stream.md", "sub/a.md",
                ".hidden.md", " page.md", "MEMORY.md", "note.pdf", "notes\u202e.md"}) {
            require(!HerMemoryPages.canPreview(rejected), "reject non-page names");
        }
        require(HerMemoryPages.previewText("other.md", page) == null, "a different page cannot replace the selected note");
        require(HerMemoryPages.previewText(name, page.put("text", "")) != null, "an empty page is still a valid preview");
        require(HerMemoryPages.previewText(name, page.put("text", "nul\0data")) == null, "reject binary content");
        require(HerMemoryPages.previewText(name, page.put("text", new String(new char[44000]).replace('\0', '文'))) == null,
                "bound UTF-8 bytes, not just characters");
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
