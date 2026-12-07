package ai.hermesh.android;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Finds a delivered snapshot's exact original message in the selected main conversation. */
final class HerDeliveryNavigation {
    // Match iPhone's bounded look-back for files sent by Her.
    static final int MAX_HISTORY_PAGES = 50;

    record Transcript(HerReplyDraft.Target target, List<HerPage.Line> rows, String before) {}
    record Anchor(HerReplyDraft.Target target, HerDeliveryPreview.Ref file, int generation) {}

    interface History {
        boolean earlier(HerReplyDraft.Target target, String before, Consumer<Boolean> received);
    }

    private final Supplier<Transcript> current;
    private final History history;
    private final Runnable openChat, unavailable;
    private final Consumer<Anchor> reveal;
    private int generation;
    private Anchor active;

    HerDeliveryNavigation(Supplier<Transcript> current, History history, Runnable openChat,
                          Consumer<Anchor> reveal, Runnable unavailable) {
        this.current = current;
        this.history = history;
        this.openChat = openChat;
        this.reveal = reveal;
        this.unavailable = unavailable;
    }

    boolean show(String machine, String bot, HerDeliveryPreview.Ref ref) {
        Transcript transcript = current.get();
        if (transcript == null || !transcript.target.valid() || !transcript.target.task().isEmpty()
                || !machine.equals(transcript.target.machine()) || !bot.equals(transcript.target.bot())
                || !sourceIn(ref, bot, transcript.target.session())) return false;
        int ticket = ++generation;
        Anchor anchor = new Anchor(transcript.target, ref, ticket);
        active = anchor;
        openChat.run();
        locate(ticket, anchor, new HashSet<>());
        return true;
    }

    void cancel() { active = null; generation++; }

    boolean latest(Anchor anchor) { return generation == anchor.generation; }

    boolean searchingFor(HerReplyDraft.Target target) { return active != null && active.target.equals(target); }

    void targetChanged(HerReplyDraft.Target target) {
        if (active != null && !searchingFor(target)) cancel();
    }

    private boolean current(int ticket, Anchor anchor, Transcript transcript) {
        if (generation != ticket) return false;
        if (transcript != null && anchor.target.equals(transcript.target)) return true;
        cancel();
        return false;
    }

    private void locate(int ticket, Anchor anchor, Set<String> requested) {
        Transcript transcript = current.get();
        if (!current(ticket, anchor, transcript)) return;
        if (row(transcript.rows, anchor.file) >= 0) {
            active = null;
            reveal.accept(anchor);
            return;
        }
        String before = transcript.before;
        if (before.isEmpty() || requested.size() >= MAX_HISTORY_PAGES || !requested.add(before)
                || !history.earlier(anchor.target, before, received -> {
                    if (!current(ticket, anchor, current.get())) return;
                    if (received) locate(ticket, anchor, requested);
                    else unavailable();
                })) unavailable();
    }

    private void unavailable() {
        active = null;
        unavailable.run();
    }

    static boolean sourceIn(HerDeliveryPreview.Ref file, String bot, String session) {
        return file != null && !session.isEmpty() && session.equals(file.session()) && bot.equals(file.bot())
                && !file.call().isBlank() && file.call().length() <= 256
                && file.call().codePoints().noneMatch(c -> Character.isISOControl(c)
                        || Character.isSpaceChar(c) || Character.isWhitespace(c));
    }

    static int row(List<HerPage.Line> rows, HerDeliveryPreview.Ref wanted) {
        int found = -1;
        for (int i = 0; i < rows.size(); i++) {
            HerPage.Line line = rows.get(i);
            if (!wanted.call().equals(line.id()) || line.files().stream().noneMatch(file -> sameVersion(wanted, file))) continue;
            if (found >= 0) return -1;
            found = i;
        }
        return found;
    }

    private static boolean sameVersion(HerDeliveryPreview.Ref a, HerDeliveryPreview.Ref b) {
        return a.bot().equals(b.bot()) && a.session().equals(b.session()) && a.call().equals(b.call())
                && a.snapshot().equals(b.snapshot()) && a.file().hash().equals(b.file().hash())
                && a.file().name().equals(b.file().name()) && a.file().size() == b.file().size();
    }
}
