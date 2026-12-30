package com.hirosi.fpbrowser;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;

/**
 * A LOCAL group of accounts ("叠号式群聊"): a named set of environment
 * UUIDs plus a locally stored message history. This is not any platform's
 * native group chat — broadcasting fills the same text into each member
 * account's page input box and the user sends it manually per account.
 * Pure Java + org.json so it is unit-testable on a desktop JVM.
 */
public class GroupChat {
    public String uuid;
    public String name;
    public final LinkedHashSet<String> memberUuids = new LinkedHashSet<>();
    public long createdAt;
    public long updatedAt;

    public static class Message {
        public String id;
        public long ts;
        public String sender;
        public String text;

        public Message() {}

        public Message(String sender, String text) {
            this.id = UUID.randomUUID().toString();
            this.ts = System.currentTimeMillis();
            this.sender = sender == null ? "我" : sender;
            this.text = text == null ? "" : text;
        }

        public JSONObject toJson() throws JSONException {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("ts", ts);
            o.put("sender", sender);
            o.put("text", text);
            return o;
        }

        public static Message fromJson(JSONObject o) {
            Message m = new Message();
            m.id = o.optString("id", UUID.randomUUID().toString());
            m.ts = o.optLong("ts", 0);
            m.sender = o.optString("sender", "我");
            m.text = o.optString("text", "");
            return m;
        }
    }

    public final List<Message> messages = new ArrayList<>();

    public GroupChat() {}

    public static GroupChat create(String name) {
        GroupChat g = new GroupChat();
        g.uuid = UUID.randomUUID().toString();
        g.name = name == null || name.trim().isEmpty() ? "未命名群组" : name.trim();
        long now = System.currentTimeMillis();
        g.createdAt = now;
        g.updatedAt = now;
        return g;
    }

    public void touch() { updatedAt = System.currentTimeMillis(); }

    public Message addMessage(String sender, String text) {
        Message m = new Message(sender, text);
        messages.add(m);
        // Keep history bounded (storage is tight on the target device).
        while (messages.size() > 500) messages.remove(0);
        touch();
        return m;
    }

    /** Plain-text history export. */
    public String exportHistoryText() {
        StringBuilder sb = new StringBuilder();
        sb.append("群组：").append(name).append("（本地群组，非平台原生群聊）\n");
        java.text.SimpleDateFormat fmt =
                new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT);
        for (Message m : messages) {
            sb.append('[').append(fmt.format(new java.util.Date(m.ts))).append("] ")
                    .append(m.sender).append("：").append(m.text).append('\n');
        }
        return sb.toString();
    }

    public JSONObject toJson(boolean includeMessages) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("uuid", uuid);
        o.put("name", name);
        JSONArray members = new JSONArray();
        for (String u : memberUuids) members.put(u);
        o.put("memberUuids", members);
        o.put("createdAt", createdAt);
        o.put("updatedAt", updatedAt);
        if (includeMessages) {
            JSONArray arr = new JSONArray();
            for (Message m : messages) arr.put(m.toJson());
            o.put("messages", arr);
        }
        return o;
    }

    public static GroupChat fromJson(JSONObject o) {
        GroupChat g = new GroupChat();
        g.uuid = o.optString("uuid", UUID.randomUUID().toString());
        g.name = o.optString("name", "未命名群组");
        JSONArray members = o.optJSONArray("memberUuids");
        if (members != null) {
            for (int i = 0; i < members.length(); i++) {
                String u = members.optString(i, "");
                if (!u.isEmpty()) g.memberUuids.add(u);
            }
        }
        g.createdAt = o.optLong("createdAt", System.currentTimeMillis());
        g.updatedAt = o.optLong("updatedAt", g.createdAt);
        JSONArray msgs = o.optJSONArray("messages");
        if (msgs != null) {
            for (int i = 0; i < msgs.length(); i++) {
                JSONObject mo = msgs.optJSONObject(i);
                if (mo != null) g.messages.add(Message.fromJson(mo));
            }
        }
        return g;
    }

    /**
     * Merge incoming groups into local by UUID. New groups are added;
     * conflicts keep the newer definition (name/members) and union the
     * message histories de-duplicated by message id, sorted by time.
     * Returns {added, updated} counts. Mutates and returns {@code local}.
     */
    public static int[] mergeInto(List<GroupChat> local, List<GroupChat> incoming) {
        int added = 0, updated = 0;
        java.util.Map<String, GroupChat> byUuid = new java.util.HashMap<>();
        for (GroupChat g : local) byUuid.put(g.uuid, g);
        for (GroupChat inc : incoming) {
            GroupChat cur = byUuid.get(inc.uuid);
            if (cur == null) {
                local.add(inc);
                byUuid.put(inc.uuid, inc);
                added++;
            } else {
                boolean changed = false;
                if (inc.updatedAt > cur.updatedAt) {
                    cur.name = inc.name;
                    cur.memberUuids.clear();
                    cur.memberUuids.addAll(inc.memberUuids);
                    cur.updatedAt = inc.updatedAt;
                    changed = true;
                }
                java.util.Set<String> ids = new LinkedHashSet<>();
                for (Message m : cur.messages) ids.add(m.id);
                for (Message m : inc.messages) {
                    if (ids.add(m.id)) { cur.messages.add(m); changed = true; }
                }
                java.util.Collections.sort(cur.messages,
                        (a, b) -> Long.compare(a.ts, b.ts));
                if (changed) updated++;
            }
        }
        return new int[]{added, updated};
    }
}
