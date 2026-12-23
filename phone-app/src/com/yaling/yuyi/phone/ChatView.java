package com.yaling.yuyi.phone;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;

/**
 * Page 2 ("语忆对话"): Apple iMessage + Apple Intelligence Memory QA experience.
 * Supports multi-turn sessions, date scoping, live token streaming, and clickable audio citations.
 */
public class ChatView extends LinearLayout {

    private final Context ctx;
    private final AppleTheme theme;
    private final PhonePrefs prefs;
    private final YuyiDb db;
    private final MemoryRagEngine rag;
    private final TimelineView.PlayAction playAction;
    private final TimelineView.HostActions hostActions;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private String currentSessionId;
    private String scopeDate = ""; // "" = all days
    private volatile boolean sending = false;

    private TextView tvSessionSub;
    private TextView btnScope;
    private ScrollView msgScroll;
    private LinearLayout msgContainer;
    private EditText etInput;
    private TextView btnSend;

    public ChatView(Context ctx, AppleTheme theme, TimelineView.PlayAction playAction, TimelineView.HostActions hostActions) {
        super(ctx);
        this.ctx = ctx;
        this.theme = theme;
        this.prefs = new PhonePrefs(ctx);
        this.db = YuyiDb.get(ctx);
        this.rag = new MemoryRagEngine(db, prefs);
        this.playAction = playAction;
        this.hostActions = hostActions;

        setOrientation(VERTICAL);
        setBackgroundColor(theme.bgGrouped);

        List<YuyiDb.ChatSession> sessions = db.listChatSessions(1);
        if (sessions.isEmpty()) {
            currentSessionId = db.createChatSession("新记忆对话", "").sessionId;
        } else {
            currentSessionId = sessions.get(0).sessionId;
        }

        buildLayout();
        renderMessages();
    }

    private void buildLayout() {
        // iOS Large Title + Compact Action Pills
        LinearLayout top = new LinearLayout(ctx);
        top.setOrientation(HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setBackgroundColor(theme.bgGrouped);
        top.setPadding(dp(16), dp(14), dp(14), dp(10));

        LinearLayout titleCol = new LinearLayout(ctx);
        titleCol.setOrientation(VERTICAL);
        titleCol.setLayoutParams(new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView tvTitle = new TextView(ctx);
        tvTitle.setText("对话");
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        tvTitle.setTextColor(theme.labelPrimary);
        titleCol.addView(tvTitle);

        tvSessionSub = new TextView(ctx);
        tvSessionSub.setText("检索随身录音记忆");
        tvSessionSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvSessionSub.setTextColor(theme.labelSecondary);
        tvSessionSub.setSingleLine(true);
        titleCol.addView(tvSessionSub);
        top.addView(titleCol);

        btnScope = AppleUiKit.pillLabel(ctx, "全部日期", theme.surface, theme.labelPrimary);
        btnScope.setOnClickListener(v -> showScopePicker());
        top.addView(btnScope);

        TextView btnHist = AppleUiKit.pillLabel(ctx, "历史", theme.surface, theme.labelPrimary);
        LayoutParams hlp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.setMargins(dp(6), 0, 0, 0);
        btnHist.setLayoutParams(hlp);
        btnHist.setOnClickListener(v -> showSessionHistory());
        top.addView(btnHist);

        TextView btnNew = AppleUiKit.pillLabel(ctx, "＋", theme.blueSoftBg, theme.blue);
        LayoutParams nlp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.setMargins(dp(6), 0, 0, 0);
        btnNew.setLayoutParams(nlp);
        btnNew.setOnClickListener(v -> {
            if (sending) return;
            currentSessionId = db.createChatSession("新记忆对话", scopeDate).sessionId;
            renderMessages();
        });
        top.addView(btnNew);
        addView(top);

        // Message stream
        msgScroll = new ScrollView(ctx);
        msgScroll.setFillViewport(true);
        msgScroll.setVerticalScrollBarEnabled(false);
        msgScroll.setLayoutParams(new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        msgContainer = new LinearLayout(ctx);
        msgContainer.setOrientation(VERTICAL);
        msgContainer.setPadding(dp(16), dp(6), dp(16), dp(16));
        msgScroll.addView(msgContainer);
        addView(msgScroll);

        // iOS 18 Capsule Input Bar
        addView(AppleUiKit.hairline(ctx, theme, 0));
        LinearLayout inputBar = new LinearLayout(ctx);
        inputBar.setOrientation(HORIZONTAL);
        inputBar.setGravity(Gravity.CENTER_VERTICAL);
        inputBar.setBackgroundColor(theme.barBg);
        inputBar.setPadding(dp(12), dp(8), dp(12), dp(8));

        etInput = new EditText(ctx);
        etInput.setHint("问问你的录音记忆…");
        etInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        etInput.setTextColor(theme.labelPrimary);
        etInput.setHintTextColor(theme.labelTertiary);
        etInput.setMaxLines(4);
        etInput.setBackground(AppleUiKit.roundRectBorder(theme.surface, dp(20), 1, theme.cardBorder));
        etInput.setPadding(dp(15), dp(9), dp(15), dp(9));
        etInput.setLayoutParams(new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        inputBar.addView(etInput);

        btnSend = new TextView(ctx);
        btnSend.setText("↑");
        btnSend.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        btnSend.setTypeface(Typeface.DEFAULT_BOLD);
        btnSend.setTextColor(Color.WHITE);
        btnSend.setGravity(Gravity.CENTER);
        GradientDrawable sendBg = new GradientDrawable();
        sendBg.setShape(GradientDrawable.OVAL);
        sendBg.setColor(theme.blue);
        btnSend.setBackground(sendBg);
        LayoutParams slp = new LayoutParams(dp(36), dp(36));
        slp.setMargins(dp(8), 0, 0, 0);
        btnSend.setLayoutParams(slp);
        btnSend.setOnClickListener(v -> sendCurrentInput());
        inputBar.addView(btnSend);

        addView(inputBar);
    }

    public void renderMessages() {
        btnScope.setText(scopeDate.isEmpty() ? "全部" : scopeDate.substring(5));
        msgContainer.removeAllViews();

        List<YuyiDb.ChatMessage> msgs = db.getChatMessages(currentSessionId);
        if (msgs.isEmpty()) {
            PhonePrefs.ModelConfig cfg = prefs.getChatConfig();
            tvSessionSub.setText(cfg.isReady() ? ("模型 · " + cfg.model) : "尚未配置对话模型");
            renderWelcomeCard();
            return;
        }
        tvSessionSub.setText(shorten(msgs.get(0).content, 18));

        for (YuyiDb.ChatMessage m : msgs) {
            addMessageBubble(m.role, m.content, m.citationsJson);
        }
        scrollToBottom();
    }

    private void renderWelcomeCard() {
        LinearLayout hero = new LinearLayout(ctx);
        hero.setOrientation(VERTICAL);
        hero.setGravity(Gravity.CENTER_HORIZONTAL);
        hero.setPadding(dp(8), dp(18), dp(8), dp(18));

        // Selected Style 3 Sonic Intelligence Orb Icon
        ImageView orb = new ImageView(ctx);
        orb.setImageResource(R.mipmap.ic_launcher_round);
        LayoutParams olp = new LayoutParams(dp(64), dp(64));
        olp.setMargins(0, 0, 0, dp(12));
        orb.setLayoutParams(olp);
        hero.addView(orb);

        TextView title = new TextView(ctx);
        title.setText("语忆智能记忆");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(theme.labelPrimary);
        hero.addView(title);

        PhonePrefs.ModelConfig chatCfg = prefs.getChatConfig();
        TextView sub = new TextView(ctx);
        sub.setText(chatCfg.isReady()
                ? "我会检索你的手表时间线与逐字稿作答，\n并附上可一键回放的原声时间锚点。"
                : "请先在「设置」中填入自定义模型 API Key，\n即可随时针对录音内容进行多轮问答。");
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        sub.setTextColor(theme.labelSecondary);
        sub.setGravity(Gravity.CENTER);
        sub.setPadding(0, dp(6), 0, dp(16));
        sub.setLineSpacing(dp(3), 1f);
        hero.addView(sub);

        if (!chatCfg.isReady()) {
            TextView goCfg = AppleUiKit.pillLabel(ctx, "前往配置模型 ›", theme.blue, Color.WHITE);
            goCfg.setPadding(dp(16), dp(9), dp(16), dp(9));
            LayoutParams clp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            clp.setMargins(0, 0, 0, dp(18));
            goCfg.setLayoutParams(clp);
            goCfg.setOnClickListener(v -> {
                if (hostActions != null) hostActions.onOpenSettings();
            });
            hero.addView(goCfg);
        }

        msgContainer.addView(hero);

        // Suggested iOS inset prompt cards
        LinearLayout promptGroup = AppleUiKit.insetCard(ctx, theme, 16);
        String[] prompts = {
                "按时间线总结我今天都做了哪些事情？",
                "今天录音里有哪些需要跟进的待办事项？",
                "昨天下午我和别人聊了什么重点？",
                "最近几天我提到过哪些想法或计划？"
        };
        for (int i = 0; i < prompts.length; i++) {
            final String p = prompts[i];
            if (i > 0) promptGroup.addView(AppleUiKit.hairline(ctx, theme, 16));
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(15), dp(13), dp(14), dp(13));

            TextView star = new TextView(ctx);
            star.setText("✦");
            star.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            star.setTextColor(theme.purple);
            star.setPadding(0, 0, dp(10), 0);
            row.addView(star);

            TextView tvP = new TextView(ctx);
            tvP.setText(p);
            tvP.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            tvP.setTextColor(theme.labelPrimary);
            tvP.setLayoutParams(new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(tvP);

            TextView arrow = new TextView(ctx);
            arrow.setText("↗");
            arrow.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            arrow.setTextColor(theme.labelTertiary);
            row.addView(arrow);

            row.setOnClickListener(v -> {
                etInput.setText(p);
                sendCurrentInput();
            });
            promptGroup.addView(row);
        }
        msgContainer.addView(promptGroup);
    }

    private void sendCurrentInput() {
        if (sending) return;
        String q = etInput.getText().toString().trim();
        if (q.isEmpty()) return;
        if (!prefs.getChatConfig().isReady()) {
            Toast.makeText(ctx, "请先在底部「设置」中配置模型 API Key", Toast.LENGTH_LONG).show();
            if (hostActions != null) hostActions.onOpenSettings();
            return;
        }

        etInput.setText("");
        sending = true;
        btnSend.setText("…");

        List<YuyiDb.ChatMessage> existing = db.getChatMessages(currentSessionId);
        if (existing.isEmpty()) {
            db.updateSessionTitle(currentSessionId, shorten(q, 16));
            msgContainer.removeAllViews();
        }
        db.addChatMessage(currentSessionId, "user", q, "[]");
        addMessageBubble("user", q, "[]");

        TextView streamingBubble = addMessageBubble("assistant", "✦ 正在检索本地录音记忆…", "[]");
        scrollToBottom();

        new Thread(() -> {
            try {
                MemoryRagEngine.RagAnswer ans = rag.ask(currentSessionId, q, scopeDate, (delta, full) ->
                        mainHandler.post(() -> {
                            streamingBubble.setText(full);
                            scrollToBottom();
                        }));
                db.addChatMessage(currentSessionId, "assistant", ans.replyText, ans.citationsJson);
                mainHandler.post(() -> {
                    sending = false;
                    btnSend.setText("↑");
                    renderMessages();
                });
            } catch (Throwable e) {
                String errMsg = "调用模型失败：" + e.getMessage();
                db.addChatMessage(currentSessionId, "assistant", errMsg, "[]");
                mainHandler.post(() -> {
                    sending = false;
                    btnSend.setText("↑");
                    renderMessages();
                });
            }
        }, "YuyiChatThread").start();
    }

    private TextView addMessageBubble(String role, String content, String citationsJson) {
        boolean isUser = "user".equals(role);
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(VERTICAL);
        row.setGravity(isUser ? Gravity.END : Gravity.START);
        LayoutParams rlp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.setMargins(0, 0, 0, dp(12));
        row.setLayoutParams(rlp);

        TextView tv = new TextView(ctx);
        tv.setText(content);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        tv.setTextColor(isUser ? Color.WHITE : theme.labelPrimary);
        tv.setLineSpacing(dp(3), 1f);
        tv.setTextIsSelectable(true);
        tv.setPadding(dp(14), dp(10), dp(14), dp(10));

        // Authentic iMessage asymmetric bubble corners
        GradientDrawable gd = new GradientDrawable();
        float r = dp(18);
        float tail = dp(5);
        if (isUser) {
            gd.setColor(theme.blue);
            gd.setCornerRadii(new float[]{r, r, r, r, tail, tail, r, r});
        } else {
            gd.setColor(theme.surface);
            gd.setCornerRadii(new float[]{r, r, r, r, r, r, tail, tail});
            if (theme.isDark) gd.setStroke(1, theme.cardBorder);
        }
        tv.setBackground(gd);

        LayoutParams blp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (isUser) blp.setMargins(dp(46), 0, 0, 0);
        else blp.setMargins(0, 0, dp(22), 0);
        tv.setLayoutParams(blp);
        row.addView(tv);

        // Clickable audio playback citations under assistant reply
        if (!isUser && citationsJson != null && citationsJson.length() > 2) {
            try {
                JSONArray arr = new JSONArray(citationsJson);
                if (arr.length() > 0) {
                    HorizontalScrollView hs = new HorizontalScrollView(ctx);
                    hs.setHorizontalScrollBarEnabled(false);
                    hs.setPadding(0, dp(7), 0, 0);
                    LinearLayout chips = new LinearLayout(ctx);
                    chips.setOrientation(HORIZONTAL);
                    for (int i = 0; i < Math.min(arr.length(), 6); i++) {
                        JSONObject c = arr.getJSONObject(i);
                        final String chunkId = c.optString("chunk_id");
                        final int offSec = c.optInt("offset_sec", 0);
                        final String label = c.optString("label", "原声");
                        TextView chip = AppleUiKit.pillLabel(ctx, "▶ " + label, theme.blueSoftBg, theme.blue);
                        LayoutParams clp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        clp.setMargins(0, 0, dp(6), 0);
                        chip.setLayoutParams(clp);
                        chip.setOnClickListener(v -> {
                            if (playAction != null) playAction.onPlayChunk(chunkId, offSec, label);
                        });
                        chips.addView(chip);
                    }
                    hs.addView(chips);
                    row.addView(hs);
                }
            } catch (Throwable ignored) {
            }
        }

        msgContainer.addView(row);
        return tv;
    }

    private void showScopePicker() {
        List<String> dates = db.getAvailableDates(14);
        String[] items = new String[dates.size() + 1];
        items[0] = "全部日期（智能按提问识别）";
        for (int i = 0; i < dates.size(); i++) items[i + 1] = "仅限 " + dates.get(i);
        new AlertDialog.Builder(ctx)
                .setTitle("选择检索范围")
                .setItems(items, (d, which) -> {
                    scopeDate = which == 0 ? "" : dates.get(which - 1);
                    renderMessages();
                })
                .show();
    }

    private void showSessionHistory() {
        List<YuyiDb.ChatSession> list = db.listChatSessions(20);
        if (list.isEmpty()) return;
        String[] names = new String[list.size()];
        for (int i = 0; i < list.size(); i++) {
            names[i] = list.get(i).title + " (" + YuyiProtocol.dateKey(list.get(i).updatedAt).substring(5) + ")";
        }
        new AlertDialog.Builder(ctx)
                .setTitle("历史记忆会话")
                .setItems(names, (d, which) -> {
                    currentSessionId = list.get(which).sessionId;
                    renderMessages();
                })
                .show();
    }

    private void scrollToBottom() {
        msgScroll.post(() -> msgScroll.fullScroll(View.FOCUS_DOWN));
    }

    private String shorten(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private int dp(int v) {
        return AppleUiKit.dp(ctx, v);
    }
}
