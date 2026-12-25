package com.dayu.crunner;

import android.content.Context;
import android.content.SharedPreferences;
import android.icu.text.BreakIterator;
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
    private static final int MAX_AUTO_TITLE = 40;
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

        Settings(String endpoint, String model, boolean hasKey) {
            this.endpoint = endpoint;
            this.model = model;
            this.hasKey = hasKey;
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
                if (convo.updatedAt < 0) {
                    File file = conversationFile(convo).getBaseFile();
                    long backupModified = new File(file.getPath() + ".bak").lastModified();
                    convo.updatedAt = backupModified > 0 ? backupModified : file.lastModified();
                    migrated = true;
                }
                if (!convo.manuallyNamed && DEFAULT_TITLE.equals(convo.title) && recoverAutoName(convo)) {
                    convo.updatedAt = Math.max(convo.updatedAt, conversationFile(convo).getBaseFile().lastModified());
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
        if (migrated) saveIndex();
    }

    Conversation add() {
        return add(DEFAULT_TITLE, false);
    }

    Conversation add(String title) {
        return add(title, true);
    }

    Conversation createBranch(Conversation source, String action, String selection) {
        Conversation branch = add(DEFAULT_TITLE, false);
        branch.parentId = source == null ? "" : source.id;
        branch.branchAction = action == null ? "" : action.trim();
        branch.branchSelection = selection == null ? "" : selection.substring(0, Math.min(selection.length(), MAX_INPUT));
        branch.endpoint = source == null ? "" : source.endpoint;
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
        autoName(branch);
        return branch;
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
        children.sort(NEWEST_FIRST);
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
        convo.title = title;
        convo.manuallyNamed = true;
        if (saveUpdatedIndex(convo)) return true;
        convo.title = previousTitle;
        convo.manuallyNamed = wasManuallyNamed;
        return false;
    }

    boolean saveActivity(Conversation convo) {
        if (!save(convo)) return false;
        String previousTitle = convo.title;
        autoName(convo);
        if (saveUpdatedIndex(convo)) return true;
        convo.title = previousTitle;
        return false;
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
                        .put("pinned", convo.pinned));
            }
            return prefs.edit().putString("conversations", array.toString())
                    .putString("selected", selected.id).commit();
        } catch (JSONException e) {
            return false;
        }
    }

    void autoName(Conversation convo) {
        if (convo.manuallyNamed) return;
        if (!convo.branchAction.isEmpty()) {
            String selected = automaticTitle(convo.branchSelection);
            convo.title = "旁聊 · " + convo.branchAction + (DEFAULT_TITLE.equals(selected) ? "" : " · " + selected);
            return;
        }
        if (convo.turns == null || convo.turns.isEmpty()) return;
        convo.title = automaticTitle(convo.turns.get(0).prompt);
    }

    private boolean recoverAutoName(Conversation convo) {
        try {
            JSONArray turns = readContent(conversationFile(convo)).getJSONArray("turns");
            if (turns.length() > 0) {
                if (convo.branchAction.isEmpty()) convo.title = automaticTitle(turns.getJSONObject(0).getString("prompt"));
                else convo.title = "旁聊 · " + convo.branchAction;
                return !DEFAULT_TITLE.equals(convo.title);
            }
        } catch (JSONException | IOException ignored) {}
        return false;
    }

    private static String automaticTitle(String prompt) {
        StringBuilder normalized = new StringBuilder();
        boolean spacePending = false;
        for (int i = 0; i < prompt.length(); ) {
            int codePoint = prompt.codePointAt(i);
            i += Character.charCount(codePoint);
            if (Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint) || codePoint == 0x85) {
                spacePending = normalized.length() > 0;
            } else {
                if (spacePending) normalized.append(' ');
                normalized.appendCodePoint(codePoint);
                spacePending = false;
            }
        }
        if (normalized.length() == 0) return DEFAULT_TITLE;
        String title = normalized.toString();
        if (title.length() <= MAX_AUTO_TITLE) return title;
        BreakIterator characters = BreakIterator.getCharacterInstance(Locale.ROOT);
        characters.setText(title);
        int end = characters.first();
        for (int i = 0; i < MAX_AUTO_TITLE; i++) {
            end = characters.next();
            if (end == BreakIterator.DONE || end == title.length()) return title;
        }
        return title.substring(0, end).trim();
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
                prefs.contains("key_cipher") && prefs.contains("key_iv"));
    }

    boolean saveSettings(String endpoint, String model, String key) throws GeneralSecurityException, IOException {
        Settings current = settings();
        SharedPreferences.Editor editor = prefs.edit().putString("endpoint", endpoint).putString("model", model);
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
