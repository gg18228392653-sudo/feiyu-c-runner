package com.dayu.crunner;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Locale;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

final class AiChatStore {
    static final int MAX_CONVERSATIONS = 80;
    static final int MAX_TURNS = 80;
    static final int MAX_INPUT = 24_000;
    private static final String DEFAULT_TITLE = "新对话";
    private static final String DEFAULT_BRANCH_TITLE = "新旁聊";
    private static final Comparator<Conversation> NEWEST_FIRST =
            Comparator.comparingLong((Conversation convo) -> convo.updatedAt).reversed();
    private static final Comparator<Conversation> HISTORY_FIRST =
            Comparator.comparing((Conversation convo) -> !convo.pinned).thenComparing(NEWEST_FIRST);
    private static final String KEY_ALIAS = "crunner.ai.chat.v1";
    private static final String CIPHER = "AES/GCM/NoPadding";

    static final class Turn {
        final String prompt;
        String reply = "";
        String reasoning = "";
        String state = "";
        boolean complete;

        Turn(String prompt) { this.prompt = prompt; }
    }

    static final class Conversation {
        final String id;
        String title;
        boolean manuallyNamed;
        boolean pinned;
        long updatedAt;
        String parentId = "";
        String branchAction = "";
        String branchSelection = "";
        String draft = "";
        String endpoint = "";
        String titleSummary = "";
        String titleFingerprint = "";
        int branchIndex;
        int titleRequestGeneration;
        String titlePendingFingerprint = "";
        AiChatClient.Request titleRequest;
        ArrayList<Turn> turns;

        Conversation(String id, String title, boolean manuallyNamed, long updatedAt) {
            this.id = id;
            this.title = title;
            this.manuallyNamed = manuallyNamed;
            this.updatedAt = updatedAt;
        }
    }

    static final class Settings {
        final String endpoint;
        final String model;
        final boolean hasKey;
        final String reasoningEffort;
        final ArrayList<String> availableEfforts;
        final boolean customEfforts;

        Settings(String endpoint, String model, boolean hasKey, String reasoningEffort,
                 ArrayList<String> availableEfforts, boolean customEfforts) {
            this.endpoint = endpoint;
            this.model = model;
            this.hasKey = hasKey;
            this.reasoningEffort = reasoningEffort;
            this.availableEfforts = availableEfforts;
            this.customEfforts = customEfforts;
        }
    }

    private final SharedPreferences prefs;
    private final File directory;
    final ArrayList<Conversation> conversations = new ArrayList<>();
    Conversation selected;

    AiChatStore(Context context) {
        prefs = context.getSharedPreferences("ai_chat", Context.MODE_PRIVATE);
        directory = new File(context.getNoBackupFilesDir(), "ai-chat");
        String selectedId = prefs.getString("selected", "");
        boolean migrated = false;
        try {
            JSONArray index = new JSONArray(prefs.getString("conversations", "[]"));
            for (int i = 0; i < index.length(); i++) {
                JSONObject item = index.optJSONObject(i);
                if (item == null) continue;
                String id = item.optString("id");
                if (!id.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) continue;
                String title = item.optString("title", DEFAULT_TITLE);
                Conversation convo = new Conversation(id, title,
                        item.optBoolean("manuallyNamed", !DEFAULT_TITLE.equals(title)),
                        item.optLong("updatedAt", -1));
                convo.pinned = item.optBoolean("pinned", false);
                convo.parentId = item.optString("parentId", "");
                convo.branchAction = item.optString("branchAction", "");
                convo.branchSelection = item.optString("branchSelection", "");
                convo.titleSummary = item.optString("titleSummary", "");
                convo.titleFingerprint = item.optString("titleFingerprint", "");
                convo.branchIndex = item.optInt("branchIndex", 0);
                if (convo.updatedAt < 0) {
                    File file = conversationFile(convo).getBaseFile();
                    long backupModified = new File(file.getPath() + ".bak").lastModified();
                    convo.updatedAt = backupModified > 0 ? backupModified : file.lastModified();
                    migrated = true;
                }
                if (!item.has("manuallyNamed")) migrated = true;
                if (!item.has("parentId") || !item.has("branchAction")) migrated = true;
                conversations.add(convo);
                if (id.equals(selectedId)) selected = convo;
            }
        } catch (JSONException ignored) {}
        conversations.sort(NEWEST_FIRST);
        if (conversations.isEmpty()) add();
        else if (selected == null) selected = conversations.get(0);
        if (assignMissingBranchIndexes()) migrated = true;
        Conversation empty = findEmptyConversation();
        if (empty != null && removeDuplicateEmptyConversations(empty)) migrated = true;
        if (migrated) saveIndex();
    }

    Conversation add() {
        return add(DEFAULT_TITLE, false);
    }

    Conversation add(String title) {
        return add(title, true);
    }

    Conversation createBranch(Conversation source, String action, String selection) {
        Conversation branch = add(DEFAULT_BRANCH_TITLE, false);
        branch.parentId = source == null ? "" : source.id;
        branch.branchAction = action == null ? "" : action.trim();
        branch.branchSelection = selection == null ? "" : selection.substring(0, Math.min(selection.length(), MAX_INPUT));
        branch.endpoint = source == null ? "" : source.endpoint;
        assignBranchIndex(branch);
        if (source != null && source.turns != null) {
            for (Turn sourceTurn : source.turns) {
                if (!sourceTurn.complete) continue;
                Turn copy = new Turn(sourceTurn.prompt);
                copy.reply = sourceTurn.reply;
                copy.reasoning = sourceTurn.reasoning;
                copy.state = sourceTurn.state;
                copy.complete = true;
                branch.turns.add(copy);
            }
        }
        return branch;
    }

    Conversation findEmptyConversation() {
        Conversation first = null;
        for (Conversation convo : conversations) {
            if (isBranch(convo) || convo.manuallyNamed || hasChildren(convo)) continue;
            if (!load(convo) || !convo.turns.isEmpty() || !convo.draft.trim().isEmpty()) continue;
            if (first == null) first = convo;
            if (convo == selected) return convo;
        }
        return first;
    }

    private boolean hasChildren(Conversation convo) {
        for (Conversation item : conversations) if (convo.id.equals(item.parentId)) return true;
        return false;
    }

    boolean removeDuplicateEmptyConversations(Conversation keep) {
        ArrayList<Conversation> removed = new ArrayList<>();
        for (Conversation convo : new ArrayList<>(conversations)) {
            if (convo == keep || isBranch(convo) || convo.manuallyNamed || hasChildren(convo)) continue;
            if (load(convo) && convo.turns.isEmpty() && convo.draft.trim().isEmpty()) removed.add(convo);
        }
        if (removed.isEmpty()) return true;
        conversations.removeAll(removed);
        Conversation previous = selected;
        selected = keep;
        if (!saveIndex()) {
            conversations.addAll(removed);
            selected = previous;
            return false;
        }
        for (Conversation convo : removed) deleteContent(convo);
        conversations.sort(NEWEST_FIRST);
        return true;
    }

    private boolean assignMissingBranchIndexes() {
        boolean changed = false;
        for (Conversation branch : conversations) {
            if (branch.parentId.isEmpty() || branch.branchIndex > 0) continue;
            int next = 1;
            for (Conversation sibling : conversations) {
                if (sibling != branch && branch.parentId.equals(sibling.parentId)) {
                    next = Math.max(next, sibling.branchIndex + 1);
                }
            }
            branch.branchIndex = next;
            changed = true;
        }
        return changed;
    }

    void assignBranchIndex(Conversation branch) {
        if (branch == null || branch.parentId.isEmpty() || branch.branchIndex > 0) return;
        int next = 1;
        for (Conversation sibling : conversations) {
            if (sibling != branch && branch.parentId.equals(sibling.parentId)) {
                next = Math.max(next, sibling.branchIndex + 1);
            }
        }
        branch.branchIndex = next;
    }

    Conversation find(String id) {
        if (id == null || id.isEmpty()) return null;
        for (Conversation item : conversations) if (id.equals(item.id)) return item;
        return null;
    }

    boolean isBranch(Conversation convo) {
        return convo != null && !convo.parentId.isEmpty() && find(convo.parentId) != null;
    }

    ArrayList<Conversation> historyOrder() {
        ArrayList<Conversation> roots = new ArrayList<>();
        for (Conversation convo : conversations) if (!isBranch(convo)) roots.add(convo);
        roots.sort((left, right) -> {
            boolean leftPinned = historyFamilyPinned(left);
            boolean rightPinned = historyFamilyPinned(right);
            if (leftPinned != rightPinned) return leftPinned ? -1 : 1;
            return Long.compare(historyActivity(right), historyActivity(left));
        });
        ArrayList<Conversation> result = new ArrayList<>();
        for (Conversation root : roots) appendHistoryFamily(result, root);
        for (Conversation convo : orderedConversations()) if (!result.contains(convo)) result.add(convo);
        return result;
    }

    private void appendHistoryFamily(ArrayList<Conversation> result, Conversation parent) {
        if (parent == null || result.contains(parent)) return;
        result.add(parent);
        ArrayList<Conversation> children = new ArrayList<>();
        for (Conversation convo : conversations) if (parent.id.equals(convo.parentId)) children.add(convo);
        children.sort((left, right) -> {
            int index = Integer.compare(left.branchIndex, right.branchIndex);
            return index != 0 ? index : Long.compare(right.updatedAt, left.updatedAt);
        });
        for (Conversation child : children) appendHistoryFamily(result, child);
    }

    long historyActivity(Conversation root) {
        long newest = root.updatedAt;
        for (Conversation convo : conversations) {
            if (root.id.equals(historyRoot(convo).id)) newest = Math.max(newest, convo.updatedAt);
        }
        return newest;
    }

    boolean historyFamilyPinned(Conversation root) {
        if (root.pinned) return true;
        for (Conversation convo : conversations) {
            if (convo.pinned && root.id.equals(historyRoot(convo).id)) return true;
        }
        return false;
    }

    Conversation historyRoot(Conversation convo) {
        Conversation root = convo;
        int depth = 0;
        while (isBranch(root) && depth++ < 16) root = find(root.parentId);
        return root;
    }

    private Conversation add(String title, boolean manuallyNamed) {
        Conversation convo = new Conversation(UUID.randomUUID().toString(), title, manuallyNamed,
                System.currentTimeMillis());
        convo.turns = new ArrayList<>();
        conversations.add(0, convo);
        conversations.sort(NEWEST_FIRST);
        selected = convo;
        return convo;
    }

    ArrayList<Conversation> orderedConversations() {
        ArrayList<Conversation> ordered = new ArrayList<>(conversations);
        ordered.sort(HISTORY_FIRST);
        return ordered;
    }

    boolean setPinned(Conversation convo, boolean pinned) {
        if (convo == null || convo.pinned == pinned) return true;
        boolean previous = convo.pinned;
        convo.pinned = pinned;
        if (!saveIndex()) {
            convo.pinned = previous;
            return false;
        }
        conversations.sort(HISTORY_FIRST);
        return true;
    }

    boolean historyMatches(Conversation convo, String query) {
        String needle = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) return true;
        if (containsHistoryText(convo.title, needle)) return true;
        try {
            JSONArray records = readContent(conversationFile(convo)).optJSONArray("turns");
            if (records == null) return false;
            for (int i = 0; i < records.length(); i++) {
                JSONObject turn = records.optJSONObject(i);
                if (turn != null && (containsHistoryText(turn.optString("prompt"), needle)
                        || containsHistoryText(turn.optString("reply"), needle))) return true;
            }
        } catch (JSONException | IOException ignored) {}
        return false;
    }

    private static boolean containsHistoryText(String text, String needle) {
        return text != null && text.toLowerCase(Locale.ROOT).contains(needle);
    }

    boolean rename(Conversation convo, String title) {
        String previousTitle = convo.title;
        boolean wasManuallyNamed = convo.manuallyNamed;
        String previousSummary = convo.titleSummary;
        String previousFingerprint = convo.titleFingerprint;
        convo.title = title;
        convo.manuallyNamed = true;
        convo.titleSummary = "";
        convo.titleFingerprint = "";
        convo.titleRequestGeneration++;
        if (saveUpdatedIndex(convo)) return true;
        convo.title = previousTitle;
        convo.manuallyNamed = wasManuallyNamed;
        convo.titleSummary = previousSummary;
        convo.titleFingerprint = previousFingerprint;
        return false;
    }

    boolean saveActivity(Conversation convo) {
        if (!save(convo)) return false;
        return saveUpdatedIndex(convo);
    }

    private boolean saveUpdatedIndex(Conversation convo) {
        long previousUpdatedAt = convo.updatedAt;
        convo.updatedAt = Math.max(previousUpdatedAt, System.currentTimeMillis());
        if (!saveIndex()) {
            convo.updatedAt = previousUpdatedAt;
            return false;
        }
        conversations.sort(NEWEST_FIRST);
        return true;
    }

    boolean saveIndex() {
        JSONArray array = new JSONArray();
        try {
            ArrayList<Conversation> sorted = orderedConversations();
            for (Conversation convo : sorted) {
                array.put(new JSONObject().put("id", convo.id).put("title", convo.title)
                        .put("manuallyNamed", convo.manuallyNamed).put("updatedAt", convo.updatedAt)
                        .put("parentId", convo.parentId).put("branchAction", convo.branchAction)
                        .put("branchIndex", convo.branchIndex).put("pinned", convo.pinned)
                        .put("titleSummary", convo.titleSummary)
                        .put("titleFingerprint", convo.titleFingerprint));
            }
            return prefs.edit().putString("conversations", array.toString())
                    .putString("selected", selected.id).commit();
        } catch (JSONException e) {
            return false;
        }
    }

    boolean needsAiTitle(Conversation convo) {
        if (convo == null || convo.manuallyNamed || convo.turns == null || convo.turns.isEmpty()) return false;
        return !titleFingerprint(convo).equals(convo.titleFingerprint);
    }

    /** Fingerprints visible dialogue content and branch context, never a draft or UI state. */
    String titleFingerprint(Conversation convo) {
        if (convo == null || convo.turns == null || convo.turns.isEmpty()) return "";
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digestText(digest, convo.branchAction);
            digestText(digest, convo.branchSelection);
            for (Turn turn : convo.turns) {
                digestText(digest, turn.prompt);
                digestText(digest, turn.reply);
            }
            byte[] bytes = digest.digest();
            StringBuilder value = new StringBuilder(bytes.length * 2);
            for (byte item : bytes) value.append(String.format(Locale.ROOT, "%02x", item & 255));
            return value.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void digestText(MessageDigest digest, String value) {
        byte[] bytes = value == null ? new byte[0] : value.getBytes(StandardCharsets.UTF_8);
        digest.update((byte) (bytes.length >>> 24));
        digest.update((byte) (bytes.length >>> 16));
        digest.update((byte) (bytes.length >>> 8));
        digest.update((byte) bytes.length);
        digest.update(bytes);
    }

    boolean applyAiTitle(Conversation convo, String title, String summary, int generation, String fingerprint) {
        if (convo == null || convo.manuallyNamed || convo.titleRequestGeneration != generation
                || !titleFingerprint(convo).equals(fingerprint)) return false;
        String previousTitle = convo.title;
        String previousSummary = convo.titleSummary;
        String previousFingerprint = convo.titleFingerprint;
        convo.title = title;
        convo.titleSummary = summary;
        convo.titleFingerprint = fingerprint;
        if (saveIndex()) return true;
        convo.title = previousTitle;
        convo.titleSummary = previousSummary;
        convo.titleFingerprint = previousFingerprint;
        return false;
    }

    boolean load(Conversation convo) {
        if (convo.turns != null) return true;
        AtomicFile file = conversationFile(convo);
        ArrayList<Turn> turns = new ArrayList<>();
        try {
            JSONObject data = readContent(file);
            JSONArray records = data.getJSONArray("turns");
            for (int i = 0; i < records.length(); i++) {
                JSONObject item = records.getJSONObject(i);
                Turn turn = new Turn(item.getString("prompt"));
                turn.reply = item.optString("reply");
                turn.reasoning = item.optString("reasoning", "");
                turn.complete = item.optBoolean("complete");
                turn.state = item.optString("state");
                if (!turn.complete && (turn.state.isEmpty() || "生成中".equals(turn.state)
                        || "思考中".equals(turn.state))) {
                    turn.state = "已中断";
                }
                turns.add(turn);
            }
            convo.draft = data.optString("draft");
            convo.endpoint = data.optString("endpoint");
            convo.parentId = data.optString("parentId", convo.parentId);
            convo.branchAction = data.optString("branchAction", convo.branchAction);
            convo.branchSelection = data.optString("branchSelection", convo.branchSelection);
        } catch (FileNotFoundException e) {
            if (file.getBaseFile().exists()) return false;
        } catch (JSONException | IOException e) {
            return false;
        }
        convo.turns = turns;
        return true;
    }

    boolean save(Conversation convo) {
        if (convo.turns == null) return false;
        if (!directory.isDirectory() && !directory.mkdirs()) return false;
        AtomicFile file = conversationFile(convo);
        FileOutputStream output = null;
        try {
            JSONArray records = new JSONArray();
            for (Turn turn : convo.turns) {
                records.put(new JSONObject().put("prompt", turn.prompt).put("reply", turn.reply)
                        .put("reasoning", turn.reasoning).put("state", turn.state).put("complete", turn.complete));
            }
            byte[] bytes = new JSONObject().put("draft", convo.draft).put("endpoint", convo.endpoint)
                    .put("parentId", convo.parentId).put("branchAction", convo.branchAction)
                    .put("branchSelection", convo.branchSelection)
                    .put("turns", records).toString().getBytes(StandardCharsets.UTF_8);
            output = file.startWrite();
            output.write(bytes);
            file.finishWrite(output);
            return true;
        } catch (JSONException | IOException e) {
            if (output != null) file.failWrite(output);
            return false;
        }
    }

    void deleteContent(Conversation convo) { conversationFile(convo).delete(); }

    private AtomicFile conversationFile(Conversation convo) {
        return new AtomicFile(new File(directory, convo.id + ".json"));
    }

    private static JSONObject readContent(AtomicFile file) throws IOException, JSONException {
        return new JSONObject(new String(file.readFully(), StandardCharsets.UTF_8));
    }

    Settings settings() {
        return new Settings(prefs.getString("endpoint", ""), prefs.getString("model", ""),
                prefs.contains("key_cipher") && prefs.contains("key_iv"),
                prefs.getString("reasoning_effort", prefs.getBoolean("deep_thinking", false) ? "medium" : "off"),
                decodeEfforts(prefs.getString("reasoning_efforts", "off,low,medium,high,xhigh,max")),
                prefs.getBoolean("reasoning_efforts_custom", false));
    }

    private static ArrayList<String> decodeEfforts(String encoded) {
        ArrayList<String> efforts = new ArrayList<>();
        try {
            JSONArray array = encoded.trim().startsWith("[") ? new JSONArray(encoded) : null;
            if (array == null) {
                for (String value : encoded.split("[,，\\s]+")) addEffort(efforts, value);
            } else {
            for (int i = 0; i < array.length(); i++) {
                addEffort(efforts, array.optString(i, ""));
            }
            }
        } catch (JSONException ignored) {}
        if (efforts.isEmpty()) efforts.addAll(java.util.Arrays.asList("off", "low", "medium", "high", "xhigh", "max"));
        if (!efforts.contains("off")) efforts.add(0, "off");
        return efforts;
    }

    private static void addEffort(ArrayList<String> values, String input) {
        String value = input.trim().toLowerCase(Locale.ROOT);
        if (value.matches("[a-z][a-z0-9_-]{0,31}") && !values.contains(value)) values.add(value);
    }

    boolean saveSettings(String endpoint, String model, String key) throws GeneralSecurityException, IOException {
        Settings current = settings();
        return saveSettings(endpoint, model, key, current.reasoningEffort, current.availableEfforts,
                current.customEfforts);
    }

    boolean saveSettings(String endpoint, String model, String key, String reasoningEffort,
                         ArrayList<String> availableEfforts, boolean customEfforts)
            throws GeneralSecurityException, IOException {
        Settings current = settings();
        ArrayList<String> normalizedEfforts = decodeEfforts(new JSONArray(availableEfforts).toString());
        String effort = reasoningEffort == null ? "off" : reasoningEffort.trim().toLowerCase(Locale.ROOT);
        if (!effort.matches("[a-z][a-z0-9_-]{0,31}")) return false;
        if (!normalizedEfforts.contains(effort)) normalizedEfforts.add(effort);
        SharedPreferences.Editor editor = prefs.edit().putString("endpoint", endpoint).putString("model", model)
                .putString("reasoning_effort", effort).putString("reasoning_efforts", new JSONArray(normalizedEfforts).toString())
                .putBoolean("reasoning_efforts_custom", customEfforts)
                .putBoolean("deep_thinking", !"off".equals(effort));
        if (!key.isEmpty()) {
            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.ENCRYPT_MODE, secret(true));
            cipher.updateAAD(endpoint.getBytes(StandardCharsets.UTF_8));
            byte[] content = cipher.doFinal(key.getBytes(StandardCharsets.UTF_8));
            editor.putString("key_cipher", Base64.encodeToString(content, Base64.NO_WRAP));
            editor.putString("key_iv", Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP));
        } else if (!current.endpoint.equals(endpoint)) {
            editor.remove("key_cipher").remove("key_iv");
        }
        return editor.commit();
    }

    boolean clearKey() { return prefs.edit().remove("key_cipher").remove("key_iv").commit(); }

    String key(Settings settings) throws GeneralSecurityException, IOException {
        String content = prefs.getString("key_cipher", "");
        String iv = prefs.getString("key_iv", "");
        if (content.isEmpty() || iv.isEmpty()) throw new GeneralSecurityException();
        Cipher cipher = Cipher.getInstance(CIPHER);
        cipher.init(Cipher.DECRYPT_MODE, secret(false), new GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)));
        cipher.updateAAD(settings.endpoint.getBytes(StandardCharsets.UTF_8));
        return new String(cipher.doFinal(Base64.decode(content, Base64.NO_WRAP)), StandardCharsets.UTF_8);
    }

    private static SecretKey secret(boolean create) throws GeneralSecurityException, IOException {
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        KeyStore.Entry entry = keyStore.getEntry(KEY_ALIAS, null);
        if (entry instanceof KeyStore.SecretKeyEntry) return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
        if (!create) throw new GeneralSecurityException();
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }

    float position(String name) { return prefs.getFloat(name, -1f); }

    void savePosition(float x, float y) { prefs.edit().putFloat("x", x).putFloat("y", y).apply(); }
}
