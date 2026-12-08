import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.awt.event.*;
import java.awt.geom.RoundRectangle2D;
import java.io.*;
import java.net.*;
import java.nio.file.Files;
import java.util.*;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Gstar录屏 桌面原生窗口（v3.0）。
 * 不再打开浏览器：本窗口直接内嵌启动 Go 录制内核，通过 127.0.0.1 的 HTTP 接口通信。
 * 纯 Java 8 + Swing/AWT，无第三方依赖，中文 / 剪贴板 / 输入法 / 文件选择均由系统提供。
 */
public class GstarUI {

    /* ---------------- 主题 ---------------- */
    static final Color BLUE = new Color(0x16, 0x77, 0xFF);
    static final Color BLUE_D = new Color(0x0E, 0x5F, 0xD8);
    static final Color CYAN = new Color(0x36, 0xCF, 0xC9);
    static final Color TEXT = new Color(0x1A, 0x1A, 0x1A);
    static final Color SUB = new Color(0x86, 0x90, 0x9C);
    static final Color LINE = new Color(0x16, 0x77, 0xFF, 34);
    static final Font F_TITLE = new Font("Dialog", Font.BOLD, 22);
    static final Font F_H = new Font("Dialog", Font.BOLD, 14);
    static final Font F_N = new Font("Dialog", Font.PLAIN, 13);
    static final Font F_S = new Font("Dialog", Font.PLAIN, 12);
    static final Font F_BIG = new Font("Dialog", Font.BOLD, 18);

    static final String[] PLAT_IDS = {"bili", "douyin", "kuaishou", "douyu", "huya"};
    static final String[] PLAT_NAMES = {"B站", "抖音", "快手", "斗鱼", "虎牙"};
    static final String[] PLAT_HINT = {
            "填房间号或直播间链接，自动取原画；扫码/填 Cookie 解锁更高画质",
            "粘贴浏览器 F12 → Network 复制的 .flv / .m3u8 流地址直录（原画质）",
            "填直播间链接或主播 ID，自动选最高码率 FLV 线路",
            "房间号可显示主播信息；录制请粘贴 F12 复制的 .flv / .m3u8",
            "填房间号或 huya.com 链接，自动解出最高档 FLV 线路"
    };
    static final String[][] QNS = {
            {"10000", "原画 (最高)"}, {"400", "蓝光"}, {"250", "超清"},
            {"150", "高清"}, {"80", "流畅"}
    };

    /* ---------------- 全局状态 ---------------- */
    static File HOME, PORT_FILE;
    static String BASE;
    static Process KERNEL;
    static JFrame FRAME;
    static String platform = "bili";
    static volatile boolean running = false;
    static final AtomicBoolean netBusy = new AtomicBoolean(false);
    static int tickCount = 0;

    /* ---------------- 控件 ---------------- */
    static final PlatButton[] plats = new PlatButton[5];
    static JTextField roomF, directF, cookieF, dirF;
    static JComboBox<String> qnBox;
    static JCheckBox mp4Box, keepBox;
    static JLabel hintL, infoL, btnHintL, footerL;
    static JLabel stTime, stSize, stRate, stQuality, stStatus, stConn;
    static BigButton startBtn;
    static DefaultListModel<String> anchorModel, fileModel;
    static JList<String> anchorList, fileList;
    static final List<Map<String, Object>> anchorData = new ArrayList<Map<String, Object>>();
    static final List<Map<String, Object>> fileData = new ArrayList<Map<String, Object>>();

    public static void main(String[] args) {
        HOME = home();
        startKernel();
        SwingUtilities.invokeLater(new Runnable() {
            @Override public void run() {
                try { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()); }
                catch (Exception ignored) {}
                buildUI();
            }
        });
    }

    /* ================= 内核进程 ================= */

    static File home() {
        try {
            File f = new File(GstarUI.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI());
            return f.isDirectory() ? f : f.getParentFile();
        } catch (Exception e) {
            return new File(".").getAbsoluteFile();
        }
    }

    /** 数据目录：deb/rpm 等系统级安装包装到只读目录时，由启动脚本用
     *  GSTAR_DATA 指向用户可写目录；解压版沿用程序目录下的 GstarData。 */
    static File dataDir() {
        String d = System.getenv("GSTAR_DATA");
        if (d != null && d.trim().length() > 0) return new File(d.trim());
        return new File(HOME, "GstarData");
    }

    static void startKernel() {
        String os = System.getProperty("os.name", "").toLowerCase();
        String kn = os.contains("win") ? "GstarRecorder.exe" : "GstarRecorder";
        File kernel = new File(HOME, kn);
        if (!kernel.exists()) fatal("未找到录制内核：\n" + kernel.getAbsolutePath());
        File data = dataDir();
        if (!data.exists()) data.mkdirs();
        PORT_FILE = new File(data, "port.txt");
        try { PORT_FILE.delete(); } catch (Exception ignored) {}
        try {
            ProcessBuilder pb = new ProcessBuilder(kernel.getAbsolutePath(),
                    "--no-browser", "--port-file", PORT_FILE.getAbsolutePath());
            pb.directory(HOME);
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(new File(data, "kernel.log")));
            KERNEL = pb.start();
            for (int i = 0; i < 120; i++) {
                if (PORT_FILE.exists() && PORT_FILE.length() > 0) {
                    String u = new String(Files.readAllBytes(PORT_FILE.toPath()), "UTF-8").trim();
                    if (u.startsWith("http://")) { BASE = u; break; }
                }
                if (!KERNEL.isAlive()) break;
                Thread.sleep(100);
            }
            if (BASE == null) fatal("录制内核启动失败，请查看\n" + new File(data, "kernel.log").getAbsolutePath());
        } catch (Exception e) {
            fatal("启动录制内核出错：" + e.getMessage());
        }
        Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
            @Override public void run() {
                if (KERNEL != null) KERNEL.destroy();
                if (PORT_FILE != null) try { PORT_FILE.delete(); } catch (Exception ignored) {}
            }
        }));
    }

    static void fatal(String msg) {
        System.err.println("[GstarUI] " + msg);
        JOptionPane.showMessageDialog(null, msg, "Gstar录屏", JOptionPane.ERROR_MESSAGE);
        System.exit(1);
    }

    /* ================= HTTP / JSON ================= */

    static Object api(final String path, final String method, final Map<String, Object> body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(BASE + path).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(4000);
        c.setReadTimeout(12000);
        c.setRequestProperty("Accept", "application/json");
        if (body != null) {
            byte[] b = Json.stringify(body).getBytes("UTF-8");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            c.setFixedLengthStreamingMode(b.length);
            OutputStream os = c.getOutputStream();
            os.write(b);
            os.flush();
            os.close();
        }
        InputStream in = c.getResponseCode() >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        if (in != null) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
        }
        c.disconnect();
        return Json.parse(new String(bo.toByteArray(), "UTF-8"));
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> map(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : new LinkedHashMap<String, Object>();
    }

    @SuppressWarnings("unchecked")
    static List<Object> list(Object o) {
        return o instanceof List ? (List<Object>) o : new ArrayList<Object>();
    }

    static String s(Object o) { return o == null ? "" : o.toString(); }
    static String s(Map<String, Object> m, String k) { return s(m.get(k)); }
    static boolean b(Object o) { return Boolean.TRUE.equals(o); }
    static int iv(Object o) { return o instanceof Number ? ((Number) o).intValue() : 0; }
    static long lv(Object o) { return o instanceof Number ? ((Number) o).longValue() : 0L; }

    static void bg(final Runnable r) {
        Thread t = new Thread(r, "gstar-net");
        t.setDaemon(true);
        t.start();
    }

    static void toast(String msg) {
        if (footerL != null) footerL.setText(msg);
    }

    static void error(String msg) {
        if (msg == null || msg.length() == 0) return;
        toast(msg);
        JOptionPane.showMessageDialog(FRAME, msg, "Gstar录屏", JOptionPane.WARNING_MESSAGE);
    }

    /* ================= 界面 ================= */

    static void buildUI() {
        FRAME = new JFrame("Gstar录屏  v2.1.0  ·  原生窗口");
        FRAME.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        FRAME.setSize(1100, 760);
        FRAME.setMinimumSize(new Dimension(900, 620));
        FRAME.setLocationRelativeTo(null);
        try {
            ImageIcon ic = new ImageIcon(new File(HOME, "gstar.png").getAbsolutePath());
            if (ic.getIconWidth() > 0) FRAME.setIconImage(ic.getImage());
        } catch (Exception ignored) {}

        BackPanel root = new BackPanel();
        root.setLayout(new BorderLayout(18, 12));
        root.setBorder(new EmptyBorder(14, 18, 10, 18));
        FRAME.setContentPane(root);

        root.add(header(), BorderLayout.NORTH);

        JPanel cols = new JPanel(new GridLayout(1, 2, 16, 0));
        cols.setOpaque(false);
        cols.add(scroll(leftColumn()));
        cols.add(scroll(rightColumn()));
        JPanel center = new JPanel(new BorderLayout(0, 10));
        center.setOpaque(false);
        center.add(cols, BorderLayout.CENTER);
        center.add(controlBar(), BorderLayout.SOUTH);
        root.add(center, BorderLayout.CENTER);

        footerL = new JLabel("就绪 · 所有请求只发往对应平台官方接口与 CDN，不经过第三方服务器");
        footerL.setFont(F_S);
        footerL.setForeground(SUB);
        footerL.setBorder(new EmptyBorder(4, 4, 0, 4));
        root.add(footerL, BorderLayout.SOUTH);

        FRAME.setVisible(true);
        loadConfig();
        new javax.swing.Timer(900, new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { refresh(); }
        }).start();
    }

    static JPanel header() {
        JPanel p = new JPanel(new BorderLayout()) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setPaint(new GradientPaint(0, 0, BLUE, getWidth(), getHeight(), CYAN));
                g2.fill(new RoundRectangle2D.Float(0, 0, getWidth(), getHeight(), 18, 18));
                g2.dispose();
            }
        };
        p.setOpaque(false);
        p.setBorder(new EmptyBorder(12, 18, 12, 18));
        p.setPreferredSize(new Dimension(0, 66));
        JLabel t = new JLabel("Gstar 录屏");
        t.setFont(F_TITLE);
        t.setForeground(Color.WHITE);
        JLabel v = new JLabel("v2.1.0   ·   五平台直播录制   ·   原生窗口");
        v.setFont(F_S);
        v.setForeground(new Color(255, 255, 255, 220));
        JPanel box = new JPanel();
        box.setOpaque(false);
        box.setLayout(new BoxLayout(box, BoxLayout.Y_AXIS));
        box.add(t);
        box.add(Box.createVerticalStrut(3));
        box.add(v);
        p.add(box, BorderLayout.WEST);
        JLabel badge = new JLabel("●  已连接内核");
        badge.setFont(F_H);
        badge.setForeground(Color.WHITE);
        p.add(badge, BorderLayout.EAST);
        return p;
    }

    static JScrollPane scroll(JPanel c) {
        JScrollPane sp = new JScrollPane(c);
        sp.setOpaque(false);
        sp.getViewport().setOpaque(false);
        sp.setBorder(null);
        sp.setHorizontalScrollBarPolicy(JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        sp.getVerticalScrollBar().setUnitIncrement(16);
        return sp;
    }

    static JPanel leftColumn() {
        JPanel c = column();

        Card c1 = new Card("平台与直播间");
        JPanel pr = new JPanel(new GridLayout(1, 5, 8, 0));
        pr.setOpaque(false);
        pr.setMaximumSize(new Dimension(3000, 40));
        ButtonGroup g = new ButtonGroup();
        for (int i = 0; i < 5; i++) {
            final int idx = i;
            plats[i] = new PlatButton(PLAT_NAMES[i]);
            g.add(plats[i]);
            plats[i].addActionListener(new ActionListener() {
                @Override public void actionPerformed(ActionEvent e) { selectPlatform(idx, true); }
            });
            pr.add(plats[i]);
        }
        c1.add(pr);
        c1.add(Box.createVerticalStrut(8));
        hintL = multi(PLAT_HINT[0]);
        c1.add(hintL);
        c1.add(Box.createVerticalStrut(8));

        roomF = field("");
        c1.add(row("房间号", roomF));
        c1.add(Box.createVerticalStrut(6));
        directF = field("");
        c1.add(row("流地址", directF));
        c1.add(Box.createVerticalStrut(6));
        qnBox = new JComboBox<String>();
        for (String[] q : QNS) qnBox.addItem(q[1]);
        qnBox.setFont(F_N);
        c1.add(row("画质", qnBox));
        c1.add(Box.createVerticalStrut(8));

        JButton resolve = small("解析 / 预览");
        resolve.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { doResolve(); }
        });
        JPanel rp = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        rp.setOpaque(false);
        rp.add(resolve);
        c1.add(rp);
        c1.add(Box.createVerticalStrut(8));
        infoL = multi("填好房间号后点「解析」可查看主播名与画质；也可以直接点开始录制。");
        c1.add(infoL);
        c.add(c1);
        c.add(Box.createVerticalStrut(12));

        Card c2 = new Card("输出设置");
        dirF = field("");
        JButton browse = small("选择…");
        browse.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { chooseDir(); }
        });
        JPanel dp = new JPanel(new BorderLayout(6, 0));
        dp.setOpaque(false);
        dp.setMaximumSize(new Dimension(3000, 32));
        dp.add(dirF, BorderLayout.CENTER);
        dp.add(browse, BorderLayout.EAST);
        c2.add(row("保存目录", dp));
        c2.add(Box.createVerticalStrut(8));
        mp4Box = check("录制完成自动转 MP4（无损重封装，不重编码）", true);
        keepBox = check("保留原始 FLV / TS 文件", false);
        c2.add(mp4Box);
        c2.add(keepBox);
        c2.add(Box.createVerticalStrut(8));
        cookieF = field("");
        c2.add(row("Cookie", cookieF));
        JLabel ck = note("B站原画 / 蓝光需登录态；可填 SESSDATA 等 Cookie，其他平台可留空。");
        c2.add(ck);
        c.add(c2);
        c.add(Box.createVerticalStrut(12));
        c.add(note("抖音 / 斗鱼有浏览器签名校验，请在「流地址」粘贴 F12 复制的 .flv / .m3u8，拿到的仍是原画质。"));
        return c;
    }

    /** 常驻底部的录制控制条：无论左栏滚到哪里，「开始/停止」始终可见。 */
    static JPanel controlBar() {
        JPanel p = new JPanel(new BorderLayout(16, 0));
        p.setOpaque(false);
        p.setPreferredSize(new Dimension(0, 72));
        p.setMinimumSize(new Dimension(0, 72));
        p.setBorder(new EmptyBorder(4, 2, 0, 2));
        startBtn = new BigButton();
        startBtn.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { toggleRecord(); }
        });
        p.add(startBtn, BorderLayout.WEST);
        btnHintL = multi("点击开始录制 · 后台持续录制，关闭窗口会自动停止");
        p.add(btnHintL, BorderLayout.CENTER);
        return p;
    }

    static JPanel rightColumn() {
        JPanel c = column();

        Card c4 = new Card("实时状态");
        stStatus = value("○  待机");
        stTime = value("00:00:00");
        stSize = value("0.00 MB");
        stRate = value("—");
        stQuality = value("—");
        stConn = value("0");
        c4.add(kv("状态", stStatus));
        c4.add(kv("已录制", stTime));
        c4.add(kv("文件大小", stSize));
        c4.add(kv("实时码率", stRate));
        c4.add(kv("画质", stQuality));
        c4.add(kv("续流次数", stConn));
        c.add(c4);
        c.add(Box.createVerticalStrut(12));

        Card c5 = new Card("录制过的主播  ·  点击可再录");
        anchorModel = new DefaultListModel<String>();
        anchorList = new JList<String>(anchorModel);
        styleList(anchorList);
        anchorList.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2) replayAnchor(anchorList.locationToIndex(e.getPoint()));
            }
        });
        c5.add(listBox(anchorList));
        JButton del = small("删除选中主播");
        del.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) {
                final int i = anchorList.getSelectedIndex();
                if (i < 0 || i >= anchorData.size()) return;
                final Map<String, Object> a = anchorData.get(i);
                bg(new Runnable() {
                    @Override public void run() {
                        Map<String, Object> p = new LinkedHashMap<String, Object>();
                        p.put("platform", s(a, "platform"));
                        p.put("room", s(a, "room"));
                        try { api("/api/anchor/remove", "POST", p); } catch (Exception ignored) {}
                        SwingUtilities.invokeLater(new Runnable() {
                            @Override public void run() { loadConfig(); }
                        });
                    }
                });
            }
        });
        JPanel dp = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 4));
        dp.setOpaque(false);
        dp.add(del);
        c5.add(dp);
        c.add(c5);
        c.add(Box.createVerticalStrut(12));

        Card c6 = new Card("录制文件");
        fileModel = new DefaultListModel<String>();
        fileList = new JList<String>(fileModel);
        styleList(fileList);
        fileList.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2) {
                    bg(new Runnable() {
                        @Override public void run() {
                            try { api("/api/reveal", "POST", new LinkedHashMap<String, Object>()); }
                            catch (Exception ignored) {}
                        }
                    });
                }
            }
        });
        c6.add(listBox(fileList));
        JButton open = small("打开保存文件夹");
        open.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) {
                bg(new Runnable() {
                    @Override public void run() {
                        try { api("/api/reveal", "POST", new LinkedHashMap<String, Object>()); }
                        catch (Exception ignored) {}
                    }
                });
            }
        });
        JPanel op = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 4));
        op.setOpaque(false);
        op.add(open);
        c6.add(op);
        c6.add(note("双击文件行可打开所在文件夹；录完自动生成 MP4。"));
        c.add(c6);
        return c;
    }

    static JPanel column() {
        // 实现 Scrollable 让内容宽度撑满 viewport（否则 BoxLayout 只按 preferred width 排，
        // 两栏会被压在左半边、文字被裁），同时保留纵向滚动。
        JPanel p = new ColumnPanel();
        p.setOpaque(false);
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        p.setBorder(new EmptyBorder(2, 2, 12, 6));
        return p;
    }

    static class ColumnPanel extends JPanel implements Scrollable {
        @Override public Dimension getPreferredScrollableViewportSize() { return getPreferredSize(); }
        @Override public int getScrollableUnitIncrement(Rectangle r, int o, int d) { return 16; }
        @Override public int getScrollableBlockIncrement(Rectangle r, int o, int d) { return 120; }
        @Override public boolean getScrollableTracksViewportWidth() { return true; }
        @Override public boolean getScrollableTracksViewportHeight() { return false; }
    }

    static JTextField field(String t) {
        JTextField f = new JTextField(t);
        f.setFont(F_N);
        f.setForeground(TEXT);
        f.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(new Color(0xD8, 0xE2, 0xF5), 1),
                new EmptyBorder(5, 8, 5, 8)));
        f.setMaximumSize(new Dimension(3000, 32));
        return f;
    }

    static JLabel multi(String t) {
        JLabel l = new JLabel(wrap(t));
        l.setFont(F_S);
        l.setForeground(SUB);
        l.setHorizontalAlignment(SwingConstants.LEFT);
        l.setVerticalAlignment(SwingConstants.TOP);
        l.setAlignmentX(Component.LEFT_ALIGNMENT);
        l.setMaximumSize(new Dimension(3000, 3000));
        l.setBorder(new EmptyBorder(2, 2, 2, 2));
        return l;
    }

    /** 统一的多行文本包装：固定文本宽度强制换行，避免百分比宽度在 Swing 里被居中。 */
    static String wrap(String t) {
        return "<html><div style='width:330px'>" + html(t) + "</div></html>";
    }

    static JLabel note(String t) { return multi(t); }

    static JCheckBox check(String t, boolean v) {
        JCheckBox c = new JCheckBox(t, v);
        c.setFont(F_S);
        c.setForeground(TEXT);
        c.setOpaque(false);
        c.setAlignmentX(Component.LEFT_ALIGNMENT);
        return c;
    }

    static JButton small(String t) {
        JButton b = new JButton(t);
        b.setFont(F_N);
        b.setForeground(Color.WHITE);
        b.setBackground(BLUE);
        b.setOpaque(true);
        b.setBorderPainted(false);
        b.setFocusPainted(false);
        b.setBorder(new EmptyBorder(6, 14, 6, 14));
        return b;
    }

    static JLabel value(String t) {
        JLabel l = new JLabel(t);
        l.setFont(F_H);
        l.setForeground(TEXT);
        return l;
    }

    static JPanel kv(String k, JLabel v) {
        JPanel p = new JPanel(new BorderLayout(8, 0));
        p.setOpaque(false);
        p.setMaximumSize(new Dimension(3000, 30));
        JLabel l = new JLabel(k);
        l.setFont(F_S);
        l.setForeground(SUB);
        l.setPreferredSize(new Dimension(78, 24));
        p.add(l, BorderLayout.WEST);
        p.add(v, BorderLayout.CENTER);
        return p;
    }

    static JPanel row(String k, JComponent c) {
        JPanel p = new JPanel(new BorderLayout(8, 0));
        p.setOpaque(false);
        p.setMaximumSize(new Dimension(3000, 34));
        JLabel l = new JLabel(k);
        l.setFont(F_S);
        l.setForeground(SUB);
        l.setPreferredSize(new Dimension(64, 24));
        p.add(l, BorderLayout.WEST);
        p.add(c, BorderLayout.CENTER);
        return p;
    }

    static JComponent listBox(JList<String> l) {
        JScrollPane sp = new JScrollPane(l);
        sp.setBorder(BorderFactory.createLineBorder(new Color(0xE2, 0xEA, 0xF8), 1));
        sp.setPreferredSize(new Dimension(3000, 130));
        sp.setMaximumSize(new Dimension(3000, 130));
        return sp;
    }

    static void styleList(JList<String> l) {
        l.setFont(F_N);
        l.setForeground(TEXT);
        l.setSelectionBackground(new Color(0x16, 0x77, 0xFF, 40));
        l.setSelectionForeground(TEXT);
        l.setFixedCellHeight(26);
    }

    static String html(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\n", "<br>");
    }

    /* ================= 交互 ================= */

    static void selectPlatform(int idx, boolean persist) {
        platform = PLAT_IDS[idx];
        for (int i = 0; i < 5; i++) {
            plats[i].setSelected(i == idx);
            plats[i].setForeground(i == idx ? Color.WHITE : TEXT);
            plats[i].repaint();
        }
        hintL.setText(wrap(PLAT_HINT[idx]));
        qnBox.setEnabled(idx == 0);
        if (persist) {
            final Map<String, Object> p = new LinkedHashMap<String, Object>();
            p.put("platform", platform);
            p.put("qn", selectedQn());
            bg(new Runnable() {
                @Override public void run() {
                    try { api("/api/config", "POST", p); } catch (Exception ignored) {}
                }
            });
        }
    }

    static int selectedQn() {
        int i = qnBox.getSelectedIndex();
        if (i < 0) i = 0;
        return Integer.parseInt(QNS[i][0]);
    }

    static Map<String, Object> payload() {
        Map<String, Object> p = new LinkedHashMap<String, Object>();
        p.put("platform", platform);
        p.put("input", roomF.getText().trim());
        p.put("direct", directF.getText().trim());
        p.put("cookie", cookieF.getText().trim());
        p.put("qn", selectedQn());
        return p;
    }

    static Map<String, Object> settings() {
        Map<String, Object> p = new LinkedHashMap<String, Object>();
        p.put("saveDir", dirF.getText().trim());
        p.put("mp4", mp4Box.isSelected());
        p.put("keepSource", keepBox.isSelected());
        p.put("cookie", cookieF.getText().trim());
        p.put("platform", platform);
        p.put("qn", selectedQn());
        return p;
    }

    static void doResolve() {
        final Map<String, Object> p = payload();
        toast("正在解析直播间…");
        bg(new Runnable() {
            @Override public void run() {
                try {
                    api("/api/config", "POST", settings());
                    final Map<String, Object> r = map(api("/api/resolve", "POST", p));
                    SwingUtilities.invokeLater(new Runnable() {
                        @Override public void run() {
                            Map<String, Object> room = map(r.get("room"));
                            String txt = "主播：" + nvl(room, "uname", "—") + "\n"
                                    + "标题：" + nvl(room, "title", "—") + "\n"
                                    + "画质：" + nvl(room, "quality", "—") + "\n"
                                    + nvl(room, "note", "");
                            if (!b(r.get("ok"))) txt = "解析失败：" + nvl(r, "error", "未知错误") + "\n" + txt;
                            infoL.setText(wrap(txt.trim()));
                            toast(b(r.get("ok")) ? "解析完成" : "解析未成功，可改用流地址直录");
                        }
                    });
                } catch (final Exception ex) {
                    SwingUtilities.invokeLater(new Runnable() {
                        @Override public void run() { error("解析出错：" + ex.getMessage()); }
                    });
                }
            }
        });
    }

    static String nvl(Map<String, Object> m, String k, String d) {
        String v = s(m.get(k));
        return v.length() == 0 ? d : v;
    }

    static void toggleRecord() {
        if (running) {
            toast("正在停止并生成 MP4…");
            bg(new Runnable() {
                @Override public void run() {
                    try { api("/api/stop", "POST", new LinkedHashMap<String, Object>()); }
                    catch (Exception ignored) {}
                }
            });
            return;
        }
        final Map<String, Object> p = payload();
        if (s(p.get("input")).length() == 0 && s(p.get("direct")).length() == 0) {
            error("请填写房间号或粘贴流地址");
            return;
        }
        toast("正在连接直播流…");
        startBtn.setEnabled(false);
        bg(new Runnable() {
            @Override public void run() {
                try {
                    api("/api/config", "POST", settings());
                    final Map<String, Object> r = map(api("/api/start", "POST", p));
                    SwingUtilities.invokeLater(new Runnable() {
                        @Override public void run() {
                            startBtn.setEnabled(true);
                            if (b(r.get("ok"))) toast("已开始录制");
                            else error("无法开始录制：" + nvl(r, "error", "未知错误"));
                        }
                    });
                } catch (final Exception ex) {
                    SwingUtilities.invokeLater(new Runnable() {
                        @Override public void run() {
                            startBtn.setEnabled(true);
                            error("启动失败：" + ex.getMessage());
                        }
                    });
                }
            }
        });
    }

    static void chooseDir() {
        JFileChooser fc = new JFileChooser();
        fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        fc.setDialogTitle("选择录制文件保存位置");
        String cur = dirF.getText().trim();
        if (cur.length() > 0) fc.setCurrentDirectory(new File(cur));
        if (fc.showOpenDialog(FRAME) == JFileChooser.APPROVE_OPTION) {
            final String d = fc.getSelectedFile().getAbsolutePath();
            dirF.setText(d);
            final Map<String, Object> p = new LinkedHashMap<String, Object>();
            p.put("saveDir", d);
            bg(new Runnable() {
                @Override public void run() {
                    try { api("/api/config", "POST", p); } catch (Exception ignored) {}
                }
            });
        }
    }

    static void replayAnchor(int i) {
        if (i < 0 || i >= anchorData.size()) return;
        Map<String, Object> a = anchorData.get(i);
        String pid = s(a, "platform");
        int idx = 0;
        for (int j = 0; j < PLAT_IDS.length; j++) if (PLAT_IDS[j].equals(pid)) idx = j;
        selectPlatform(idx, false);
        roomF.setText(s(a, "room"));
        int qn = iv(a.get("qn"));
        for (int j = 0; j < QNS.length; j++) if (QNS[j][0].equals(String.valueOf(qn))) qnBox.setSelectedIndex(j);
        final Map<String, Object> p = new LinkedHashMap<String, Object>();
        p.put("platform", pid);
        p.put("qn", qn > 0 ? qn : selectedQn());
        bg(new Runnable() {
            @Override public void run() {
                try { api("/api/config", "POST", p); } catch (Exception ignored) {}
            }
        });
        toast("已填入 " + nvl(a, "uname", "主播") + "，点开始录制即可");
    }

    /* ================= 数据刷新 ================= */

    static void loadConfig() {
        bg(new Runnable() {
            @Override public void run() {
                try {
                    final Map<String, Object> r = map(api("/api/config", "GET", null));
                    SwingUtilities.invokeLater(new Runnable() {
                        @Override public void run() { applyConfig(r); }
                    });
                } catch (Exception ignored) {}
            }
        });
    }

    static void applyConfig(Map<String, Object> r) {
        Map<String, Object> c = map(r.get("config"));
        if (s(c.get("saveDir")).length() > 0) dirF.setText(s(c, "saveDir"));
        mp4Box.setSelected(b(c.get("mp4")));
        keepBox.setSelected(b(c.get("keepSource")));
        cookieF.setText(s(c, "cookie"));
        String pid = s(c.get("platform"));
        int idx = 0;
        for (int j = 0; j < PLAT_IDS.length; j++) if (PLAT_IDS[j].equals(pid)) idx = j;
        selectPlatform(idx, false);
        int qn = iv(c.get("qn"));
        for (int j = 0; j < QNS.length; j++) if (QNS[j][0].equals(String.valueOf(qn))) qnBox.setSelectedIndex(j);

        anchorModel.clear();
        anchorData.clear();
        for (Object o : list(r.get("anchors"))) {
            Map<String, Object> a = map(o);
            String pn = platName(s(a, "platform"));
            String name = nvl(a, "uname", "主播");
            anchorModel.addElement(name + "   ·   " + pn + "   ·   " + nvl(a, "room", "") + "   ·   " + iv(a.get("count")) + " 次");
            anchorData.add(a);
        }
        if (anchorModel.isEmpty()) anchorModel.addElement("（暂无记录，录制一次后会自动出现在这里）");

        fileModel.clear();
        fileData.clear();
        for (Object o : list(r.get("files"))) {
            Map<String, Object> f = map(o);
            fileModel.addElement(nvl(f, "name", "文件") + "    " + fmtSize(lv(f.get("size"))));
            fileData.add(f);
        }
        if (fileModel.isEmpty()) fileModel.addElement("（暂无录制文件）");
    }

    static String platName(String id) {
        for (int j = 0; j < PLAT_IDS.length; j++) if (PLAT_IDS[j].equals(id)) return PLAT_NAMES[j];
        return id;
    }

    static void refresh() {
        if (!netBusy.compareAndSet(false, true)) return;
        bg(new Runnable() {
            @Override public void run() {
                try {
                    final Map<String, Object> st = map(api("/api/status", "GET", null));
                    SwingUtilities.invokeLater(new Runnable() {
                        @Override public void run() { applyStatus(st); }
                    });
                } catch (Exception ignored) {
                } finally {
                    netBusy.set(false);
                    tickCount++;
                    if (tickCount % 6 == 0) loadConfig();
                }
            }
        });
    }

    static void applyStatus(Map<String, Object> st) {
        boolean run = b(st.get("running"));
        boolean conv = b(st.get("converting"));
        running = run;
        startBtn.setRecording(run);
        long start = lv(st.get("startAt"));
        long ms = run && start > 0 ? System.currentTimeMillis() - start : 0;
        stTime.setText(fmtDuration(ms));
        stSize.setText(fmtSize(lv(st.get("bytes"))));
        double kb = st.get("kbps") instanceof Number ? ((Number) st.get("kbps")).doubleValue() : 0;
        stRate.setText(run ? String.format(Locale.CHINA, "%.0f Kbps", kb) : "—");
        stQuality.setText(nvl(st, "quality", "—"));
        stConn.setText(String.valueOf(iv(st.get("reconnects"))));
        String ss = nvl(st, "status", "待机");
        stStatus.setText((run ? "●  " : "○  ") + ss);
        stStatus.setForeground(conv ? new Color(0xFF, 0x7D, 0x00) : (run ? BLUE : new Color(0x00, 0xB4, 0x2A)));
        btnHintL.setText(wrap(conv
                ? "正在转封装 MP4，请稍候…"
                : (run ? "后台录制中 · 点击停止并保存 · 关闭窗口也会自动停止"
                       : "点击开始录制 · 后台持续录制")));
    }

    static String fmtSize(long b) {
        if (b <= 0) return "0.00 MB";
        return String.format(Locale.CHINA, "%.2f MB", b / 1048576.0);
    }

    static String fmtDuration(long ms) {
        long t = ms / 1000;
        return String.format(Locale.CHINA, "%02d:%02d:%02d", t / 3600, (t / 60) % 60, t % 60);
    }

    /* ================= 自绘组件 ================= */

    static class BackPanel extends JPanel {
        BackPanel() { setOpaque(true); }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            g2.setPaint(new GradientPaint(0, 0, new Color(0xF7, 0xFA, 0xFF), w, h, new Color(0xE8, 0xF1, 0xFF)));
            g2.fillRect(0, 0, w, h);
            blob(g2, w * 0.12f, h * 0.18f, Math.max(w, h) * 0.42f, new Color(0x16, 0x77, 0xFF, 26));
            blob(g2, w * 0.88f, h * 0.32f, Math.max(w, h) * 0.36f, new Color(0x36, 0xCF, 0xC9, 22));
            blob(g2, w * 0.72f, h * 0.92f, Math.max(w, h) * 0.38f, new Color(0x8E, 0x7B, 0xFF, 20));
            g2.dispose();
        }
        void blob(Graphics2D g2, float x, float y, float r, Color c) {
            g2.setPaint(new RadialGradientPaint(x, y, r, new float[]{0f, 1f},
                    new Color[]{c, new Color(0, 0, 0, 0)}));
            g2.fillOval((int) (x - r), (int) (y - r), (int) (r * 2), (int) (r * 2));
        }
    }

    static class Card extends JPanel {
        Card(String title) {
            setOpaque(false);
            setLayout(new BoxLayout(this, BoxLayout.Y_AXIS));
            setBorder(new EmptyBorder(12, 16, 14, 16));
            setAlignmentX(Component.LEFT_ALIGNMENT);
            setMaximumSize(new Dimension(3000, 3000));
            JLabel l = new JLabel(title);
            l.setFont(F_H);
            l.setForeground(TEXT);
            l.setAlignmentX(Component.LEFT_ALIGNMENT);
            l.setBorder(new EmptyBorder(0, 0, 8, 0));
            add(l);
        }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(new Color(255, 255, 255, 236));
            g2.fill(new RoundRectangle2D.Float(0, 0, getWidth(), getHeight(), 18, 18));
            g2.setColor(LINE);
            g2.draw(new RoundRectangle2D.Float(0.5f, 0.5f, getWidth() - 1, getHeight() - 1, 18, 18));
            g2.dispose();
        }
    }

    static class PlatButton extends JToggleButton {
        PlatButton(String t) {
            super(t);
            setFont(F_H);
            setForeground(TEXT);
            setFocusPainted(false);
            setBorderPainted(false);
            setContentAreaFilled(false);
            setOpaque(false);
            setPreferredSize(new Dimension(0, 38));
            setMinimumSize(new Dimension(60, 38));
        }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(isSelected() ? BLUE : new Color(255, 255, 255, 220));
            g2.fill(new RoundRectangle2D.Float(0, 0, getWidth(), getHeight(), 10, 10));
            g2.setColor(isSelected() ? BLUE_D : LINE);
            g2.draw(new RoundRectangle2D.Float(0.5f, 0.5f, getWidth() - 1, getHeight() - 1, 10, 10));
            g2.dispose();
            super.paintComponent(g);
        }
    }

    static class BigButton extends JButton {
        boolean rec = false;
        BigButton() {
            setText("●  开始录制");
            setFont(F_BIG);
            setForeground(Color.WHITE);
            setFocusPainted(false);
            setBorderPainted(false);
            setContentAreaFilled(false);
            setOpaque(false);
            setPreferredSize(new Dimension(260, 62));
        }
        void setRecording(boolean r) {
            if (rec == r) return;
            rec = r;
            setText(r ? "■  停止并保存" : "●  开始录制");
            repaint();
        }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            Color a = rec ? new Color(0xFF, 0x5B, 0x5B) : BLUE;
            Color b = rec ? new Color(0xFF, 0x8A, 0x3D) : CYAN;
            g2.setPaint(new GradientPaint(0, 0, a, getWidth(), getHeight(), b));
            g2.fill(new RoundRectangle2D.Float(0, 0, getWidth(), getHeight(), 16, 16));
            g2.dispose();
            super.paintComponent(g);
        }
    }

    /* ================= 极简 JSON ================= */

    static final class Json {
        private final String s;
        private int i;
        private Json(String s) { this.s = s; }
        static Object parse(String t) {
            try { return new Json(t).value(); } catch (Exception e) { return null; }
        }
        private void ws() { while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++; }
        private Object value() {
            ws();
            if (i >= s.length()) return null;
            char c = s.charAt(i);
            if (c == '{') return object();
            if (c == '[') return array();
            if (c == '"') return string();
            if (c == 't') { i += 4; return Boolean.TRUE; }
            if (c == 'f') { i += 5; return Boolean.FALSE; }
            if (c == 'n') { i += 4; return null; }
            return number();
        }
        private Map<String, Object> object() {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            i++; ws();
            if (i < s.length() && s.charAt(i) == '}') { i++; return m; }
            while (i < s.length()) {
                ws();
                String k = string();
                ws();
                if (i < s.length() && s.charAt(i) == ':') i++;
                m.put(k, value());
                ws();
                if (i < s.length() && s.charAt(i) == ',') { i++; continue; }
                if (i < s.length() && s.charAt(i) == '}') { i++; break; }
                break;
            }
            return m;
        }
        private List<Object> array() {
            List<Object> a = new ArrayList<Object>();
            i++; ws();
            if (i < s.length() && s.charAt(i) == ']') { i++; return a; }
            while (i < s.length()) {
                a.add(value());
                ws();
                if (i < s.length() && s.charAt(i) == ',') { i++; continue; }
                if (i < s.length() && s.charAt(i) == ']') { i++; break; }
                break;
            }
            return a;
        }
        private String string() {
            StringBuilder b = new StringBuilder();
            i++;
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '"') break;
                if (c == '\\') {
                    if (i >= s.length()) break;
                    char e = s.charAt(i++);
                    if (e == 'u') {
                        if (i + 4 <= s.length()) {
                            try { b.append((char) Integer.parseInt(s.substring(i, i + 4), 16)); }
                            catch (Exception ignored) {}
                            i += 4;
                        }
                    } else {
                        switch (e) {
                            case 'n': b.append('\n'); break;
                            case 'r': b.append('\r'); break;
                            case 't': b.append('\t'); break;
                            case 'b': b.append('\b'); break;
                            case 'f': b.append('\f'); break;
                            default: b.append(e);
                        }
                    }
                } else b.append(c);
            }
            return b.toString();
        }
        private Double number() {
            int st = i;
            while (i < s.length() && "-+.eE0123456789".indexOf(s.charAt(i)) >= 0) i++;
            try { return Double.valueOf(s.substring(st, i)); } catch (Exception e) { return 0d; }
        }
        static String stringify(Map<String, Object> m) {
            StringBuilder b = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<String, Object> e : m.entrySet()) {
                if (!first) b.append(',');
                first = false;
                b.append('"').append(esc(e.getKey())).append("\":").append(v(e.getValue()));
            }
            return b.append('}').toString();
        }
        @SuppressWarnings("unchecked")
        private static String v(Object o) {
            if (o == null) return "null";
            if (o instanceof Boolean || o instanceof Number) return o.toString();
            if (o instanceof Map) return stringify((Map<String, Object>) o);
            return "\"" + esc(o.toString()) + "\"";
        }
        private static String esc(String s) {
            StringBuilder b = new StringBuilder();
            for (int j = 0; j < s.length(); j++) {
                char c = s.charAt(j);
                if (c == '"') b.append("\\\"");
                else if (c == '\\') b.append("\\\\");
                else if (c == '\n') b.append("\\n");
                else if (c == '\r') b.append("\\r");
                else if (c == '\t') b.append("\\t");
                else if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                else b.append(c);
            }
            return b.toString();
        }
    }
}
