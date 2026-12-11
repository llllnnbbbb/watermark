import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.IIOImage;
import javax.imageio.stream.ImageOutputStream;
import java.awt.AlphaComposite;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.awt.font.FontRenderContext;
import java.awt.font.TextLayout;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UnsupportedEncodingException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 图片文字水印工具 —— 仅依赖 JDK 自带类库（Java 8+），无需任何第三方 jar。
 *
 * 用法：
 *   java ImageWatermark <图片路径|图片目录> [水印文字] [选项]
 *
 * 水印文字优先级：
 *   1) 命令行 --text / --text-file / 第 2 个位置参数
 *   2) 未指定文字时，自动读取程序同目录的 watermark-text.txt（可写多行）
 *   3) 该文件不存在时，才使用内置默认文字
 *
 * 默认效果：读取 watermark-text.txt 的文字，斜向(-30°)铺满整图、红色半透明。
 *
 * 常用示例：
 *   java ImageWatermark a.jpg                      <- 直接用默认效果
 *   java ImageWatermark D:\pics\a.jpg "临时水印"   <- 本次覆盖默认文字
 *   java ImageWatermark a.jpg --pos br             <- 改回右下角单点
 *   java ImageWatermark a.jpg --color #FFFFFF      <- 改回白字
 *   java ImageWatermark D:\pics -o D:\out --angle -20
 *
 * 中文水印若在命令行里出现乱码，直接编辑 watermark-text.txt 即可（UTF-8/GBK 自动识别），
 * 也可以用 --text-file 指定其它文本文件。
 */
public class ImageWatermark {

    private static final Set<String> EXTS = new HashSet<String>(
            Arrays.asList("jpg", "jpeg", "png", "bmp", "gif"));

    private static final String DEFAULT_TEXT_FILE = "watermark-text.txt";
    private static final String DEFAULT_TEXT = "仅供内部使用";   // 文件不存在时的兜底

    // ---------------------------------------------------------------- 参数

    private static final class Opt {
        Path input;
        Path out;
        String text = DEFAULT_TEXT;
        boolean textExplicit;
        String pos = "tile";                 // 默认铺满整图
        String sizeSpec = "auto";
        String marginSpec = "auto";
        String gapSpec = "auto";
        String alphaSpec = "auto";
        String angleSpec = "auto";           // tile 默认 -30° 斜向
        String colorSpec = "#FF0000";        // 默认红色
        String fontSpec;
        boolean outline = true;
        boolean bold = true;
        boolean demo;
        boolean help;
    }

    // ---------------------------------------------------------------- 入口

    public static void main(String[] args) {
        initConsole();
        try {
            Opt o = parse(args);
            if (o.help || (args.length == 0)) {
                usage();
                return;
            }
            if (o.demo) {
                runDemo(o);
                return;
            }
            if (o.input == null) {
                fail("缺少图片路径。用 -h 查看用法。");
            }
            if (!Files.exists(o.input)) {
                fail("找不到路径：" + o.input.toAbsolutePath());
            }
            if (Files.isDirectory(o.input)) {
                batch(o);
            } else {
                Path out = (o.out == null) ? defaultOut(o.input) : o.out;
                if (Files.isDirectory(out)) {
                    out = out.resolve(o.input.getFileName().toString());
                }
                if (samePath(out, o.input)) {
                    System.out.println("[提示] 输出路径与原图相同，已自动改名以保护原图。");
                    out = defaultOut(o.input);
                }
                process(o.input, out, o);
            }
        } catch (UserError e) {
            System.out.println("[错误] " + e.getMessage());
            System.out.println("输入 -h 查看完整用法。");
            System.exit(1);
        } catch (Exception e) {
            System.out.println("[失败] " + e);
            e.printStackTrace(System.out);
            System.exit(2);
        }
    }

    /**
     * cmd / PowerShell 用系统 ANSI 代码页(中文 Windows 为 GBK)，Git Bash 之类终端要 UTF-8。
     * .bat 会带上 wm.via.cmd 标记，表示输出已经过 cmd，保持 JVM 默认编码即可。
     * 这里只调整提示文字的输出编码，不影响水印内容。
     */
    private static void initConsole() {
        if (System.getProperty("wm.via.cmd") != null) {
            return;
        }
        String msys = System.getenv("MSYSTEM");
        if (msys == null || msys.isEmpty()) {
            return;
        }
        try {
            System.setOut(new PrintStream(new FileOutputStream(FileDescriptor.out), true, "UTF-8"));
            System.setErr(new PrintStream(new FileOutputStream(FileDescriptor.err), true, "UTF-8"));
        } catch (UnsupportedEncodingException ignore) {
            // 保持 JVM 默认编码即可
        }
    }

    private static void batch(Opt o) throws IOException {
        Path inDir = o.input;
        Path outDir = (o.out == null)
                ? inDir.resolveSibling(inDir.getFileName().toString() + "_watermarked")
                : o.out;
        if (samePath(outDir, inDir)) {
            fail("批量模式的输出目录不能就是原图目录（会覆盖原图），请另选 -o 或省略 -o。");
        }
        if (Files.exists(outDir) && !Files.isDirectory(outDir)) {
            fail("批量模式下 -o 必须是目录：" + outDir);
        }
        Files.createDirectories(outDir);

        List<Path> files = new ArrayList<Path>();
        DirectoryStream<Path> ds = Files.newDirectoryStream(inDir);
        try {
            for (Path p : ds) {
                if (Files.isRegularFile(p) && EXTS.contains(ext(p.getFileName().toString()))) {
                    files.add(p);
                }
            }
        } finally {
            ds.close();
        }
        if (files.isEmpty()) {
            fail("目录里没有找到支持的图片（jpg/jpeg/png/bmp/gif）：" + inDir);
        }
        int ok = 0;
        for (Path p : files) {
            try {
                process(p, outDir.resolve(p.getFileName().toString()), o);
                ok++;
            } catch (Exception e) {
                System.out.println("[跳过] " + p.getFileName() + " -> " + e);
            }
        }
        System.out.println("批量完成：成功 " + ok + "/" + files.size() + " 张，输出目录：" + outDir.toAbsolutePath());
    }

    // ---------------------------------------------------------------- 核心

    private static void process(Path in, Path out, Opt o) throws IOException {
        BufferedImage img = ImageIO.read(in.toFile());
        if (img == null) {
            throw new IOException("不是可识别的图片格式（或文件已损坏）");
        }
        int w = img.getWidth();
        int h = img.getHeight();

        float fontSize = "auto".equalsIgnoreCase(o.sizeSpec)
                ? autoSize(w, h, isTile(o.pos))
                : parseFloat(o.sizeSpec, "--size");
        float alpha = "auto".equalsIgnoreCase(o.alphaSpec)
                ? (isTile(o.pos) ? 0.34f : 0.62f)
                : parseFloat(o.alphaSpec, "--alpha");
        if (alpha < 0f || alpha > 1f) {
            fail("--alpha 取值必须在 0 ~ 1 之间");
        }
        double angle = "auto".equalsIgnoreCase(o.angleSpec)
                ? (isTile(o.pos) ? -30.0 : 0.0)
                : Double.parseDouble(o.angleSpec);
        double margin = "auto".equalsIgnoreCase(o.marginSpec)
                ? Math.max(12.0, Math.min(w, h) * 0.035)
                : Double.parseDouble(o.marginSpec);

        Font font = resolveFont(o.fontSpec, fontSize, o.bold ? Font.BOLD : Font.PLAIN);
        Color color = parseColor(o.colorSpec);

        Graphics2D g = img.createGraphics();
        try {
            hints(g);
            g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, alpha));
            Block block = buildBlock(o.text, font, g.getFontRenderContext());
            if (!isTile(o.pos) && "auto".equalsIgnoreCase(o.sizeSpec)) {
                // 默认文字较长时（尤其窄图/竖图）自动缩字号，避免超出画布被裁切
                double maxW = Math.max(20.0, w - 2 * margin);
                double maxH = Math.max(20.0, h - 2 * margin);
                double k = Math.min(1.0, Math.min(maxW / block.width, maxH / block.height));
                if (k < 1.0) {
                    fontSize = Math.max(8f, (float) (fontSize * k * 0.98));
                    font = resolveFont(o.fontSpec, fontSize, o.bold ? Font.BOLD : Font.PLAIN);
                    block = buildBlock(o.text, font, g.getFontRenderContext());
                }
            }

            double gap = "auto".equalsIgnoreCase(o.gapSpec)
                    ? Math.max(24.0, fontSize * 2.0)
                    : Double.parseDouble(o.gapSpec);

            if (isTile(o.pos)) {
                drawTiled(g, block, w, h, gap, angle, color, o.outline, fontSize);
            } else {
                double[] xy = place(o.pos, w, h, block.width, block.height, margin);
                if (angle != 0.0) {
                    double cx = xy[0] + block.width / 2.0;
                    double cy = xy[1] + block.height / 2.0;
                    g.translate(cx, cy);
                    g.rotate(Math.toRadians(angle));
                    g.translate(-cx, -cy);
                }
                drawBlock(g, block, xy[0], xy[1], color, o.outline, fontSize);
            }
        } finally {
            g.dispose();
        }

        String fmt = ext(out.getFileName().toString());
        if (!EXTS.contains(fmt)) {
            fmt = "png";
        }
        Path parent = out.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        writeImage(img, fmt, out.toFile());
        System.out.println("已生成：" + out.toAbsolutePath()
                + "  [" + w + "x" + h + ", 字号 " + (int) fontSize + "px, 字体 " + font.getFamily() + "]");
    }

    private static void drawTiled(Graphics2D g, Block block, int w, int h,
                                  double gap, double angle, Color color,
                                  boolean outline, float fontSize) {
        double stepX = Math.max(20.0, block.width + gap);
        double stepY = Math.max(20.0, block.height + gap);
        double diag = Math.sqrt((double) w * w + (double) h * h);
        double x0 = -diag, x1 = w + diag, y0 = -diag, y1 = h + diag;
        double nx = (x1 - x0) / stepX, ny = (y1 - y0) / stepY;
        if (nx * ny > 30000) {                 // 极端小字号时防止循环爆炸
            double k = Math.sqrt(nx * ny / 30000.0);
            stepX *= k;
            stepY *= k;
        }
        g.translate(w / 2.0, h / 2.0);
        g.rotate(Math.toRadians(angle));
        g.translate(-w / 2.0, -h / 2.0);
        for (double y = y0; y <= y1; y += stepY) {
            for (double x = x0; x <= x1; x += stepX) {
                drawBlock(g, block, x, y, color, outline, fontSize);
            }
        }
    }

    private static void drawBlock(Graphics2D g, Block block, double x, double top,
                                  Color color, boolean outline, float fontSize) {
        AffineTransform old = g.getTransform();
        g.translate(x, top + block.ascent);
        if (outline) {
            g.setStroke(new BasicStroke(Math.max(1.2f, fontSize / 16f),
                    BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g.setColor(luminance(color) > 140 ? new Color(0, 0, 0, 170)
                    : new Color(255, 255, 255, 170));
            for (Shape s : block.shapes) {
                g.draw(s);
            }
        }
        g.setColor(color);
        for (Shape s : block.shapes) {
            g.fill(s);
        }
        g.setTransform(old);
    }

    /** 水印文字块：支持多行，shape 的基线在 y=0，字形位于 y 负方向。 */
    private static final class Block {
        final List<Shape> shapes = new ArrayList<Shape>();
        double width;
        double height;
        float ascent;
    }

    private static Block buildBlock(String text, Font font, FontRenderContext frc) {
        String[] lines = text.split("\\r?\\n", -1);
        TextLayout[] layouts = new TextLayout[lines.length];
        float asc = 0f, desc = 0f, lead = 0f;
        double maxW = 0;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].isEmpty() ? " " : lines[i];
            TextLayout t = new TextLayout(line, font, frc);
            layouts[i] = t;
            asc = Math.max(asc, t.getAscent());
            desc = Math.max(desc, t.getDescent());
            lead = Math.max(lead, t.getLeading());
            maxW = Math.max(maxW, t.getAdvance());
        }
        float lineH = asc + desc + lead + font.getSize2D() * 0.18f;
        Block b = new Block();
        b.ascent = asc;
        b.width = maxW;
        b.height = (lines.length - 1) * lineH + asc + desc;
        for (int i = 0; i < layouts.length; i++) {
            Shape s = layouts[i].getOutline(null);
            if (i > 0) {
                s = AffineTransform.getTranslateInstance(0, i * lineH).createTransformedShape(s);
            }
            b.shapes.add(s);
        }
        return b;
    }

    private static double[] place(String pos, int w, int h, double bw, double bh, double margin) {
        String p = pos.toLowerCase(Locale.ROOT);
        if (!Arrays.asList("tl", "tc", "tr", "ml", "mc", "mr", "bl", "bc", "br", "tile")
                .contains(p)) {
            fail("未知的 --pos：" + pos + "（可用 tl tc tr ml mc mr bl bc br tile）");
        }
        double x, y;
        char hor = p.charAt(1);
        if (hor == 'l') x = margin;
        else if (hor == 'c') x = (w - bw) / 2.0;
        else x = w - bw - margin;

        char ver = p.charAt(0);
        if (ver == 't') y = margin;
        else if (ver == 'm') y = (h - bh) / 2.0;
        else y = h - bh - margin;
        return new double[]{x, y};
    }

    private static float autoSize(int w, int h, boolean tile) {
        int base = Math.min(w, h);
        return Math.max(14f, base / (tile ? 38f : 20f));   // 平铺用小字号，重复更密更均匀
    }

    private static boolean isTile(String pos) {
        return "tile".equalsIgnoreCase(pos);
    }

    // ---------------------------------------------------------------- 字体

    /** 优先找能显示中文的字体，避免水印出现方框。 */
    private static Font resolveFont(String spec, float size, int style) {
        if (spec != null && !spec.isEmpty()) {
            File f = new File(spec);
            if (f.isFile()) {
                Font r = fromFile(f, size, style);
                if (r != null) return r;
            }
            Font r = new Font(spec, style, Math.round(size)).deriveFont(style, size);
            if (r.canDisplay('\u6c34') && !"Dialog".equals(r.getFamily())) {
                return r;
            }
            System.out.println("[提示] 指定字体不可用或不含中文，已自动改用系统中文字体。");
        }
        String[] prefer = {
                "Microsoft YaHei", "Microsoft YaHei UI", "微软雅黑", "SimHei", "黑体",
                "DengXian", "等线", "Noto Sans CJK SC", "Source Han Sans SC",
                "PingFang SC", "WenQuanYi Micro Hei", "SimSun", "宋体"
        };
        Font[] all = GraphicsEnvironment.getLocalGraphicsEnvironment().getAllFonts();
        for (String name : prefer) {
            for (Font f : all) {
                if (f.getFamily().equalsIgnoreCase(name) && f.canDisplay('\u6c34')) {
                    return f.deriveFont(style, size);
                }
            }
        }
        String[] paths = {
                "C:/Windows/Fonts/simhei.ttf", "C:/Windows/Fonts/Deng.ttf",
                "C:/Windows/Fonts/msyh.ttc", "C:/Windows/Fonts/simsun.ttc",
                "/System/Library/Fonts/PingFang.ttc",
                "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc",
                "/usr/share/fonts/truetype/wqy/wqy-microhei.ttc"
        };
        for (String s : paths) {
            Font r = fromFile(new File(s), size, style);
            if (r != null) return r;
        }
        for (Font f : all) {
            if (f.canDisplay('\u6c34') && f.canDisplay('\u5370')) {
                return f.deriveFont(style, size);
            }
        }
        System.out.println("[警告] 未找到中文字体，中文可能显示为方框；请用 --font 指定一个 ttf/ttc 文件。");
        return new Font("SansSerif", style, Math.round(size)).deriveFont(style, size);
    }

    private static Font fromFile(File f, float size, int style) {
        try {
            Font base = Font.createFont(Font.TRUETYPE_FONT, f);
            Font r = base.deriveFont(style, size);
            return r.canDisplay('\u6c34') ? r : null;
        } catch (Exception e) {
            return null;                       // .ttc 在部分 JDK 上无法加载，忽略即可
        }
    }

    // ---------------------------------------------------------------- 写文件

    private static void writeImage(BufferedImage img, String fmt, File out) throws IOException {
        BufferedImage target = "png".equals(fmt) ? img : toOpaque(img);
        if ("jpg".equals(fmt) || "jpeg".equals(fmt)) {
            ImageWriter writer = ImageIO.getImageWritersByFormatName("jpg").next();
            ImageOutputStream ios = ImageIO.createImageOutputStream(out);
            try {
                ImageWriteParam p = writer.getDefaultWriteParam();
                p.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                p.setCompressionQuality(0.92f);
                writer.setOutput(ios);
                writer.write(null, new IIOImage(target, null, null), p);
            } finally {
                try { ios.close(); } catch (Exception ignore) { }
                writer.dispose();
            }
        } else if (!ImageIO.write(target, fmt, out)) {
            throw new IOException("没有可用于 " + fmt + " 格式的编码器");
        }
    }

    /** jpg/bmp/gif 不支持透明通道，先合成到白底，避免黑底或写入失败。 */
    private static BufferedImage toOpaque(BufferedImage src) {
        BufferedImage dst = new BufferedImage(src.getWidth(), src.getHeight(),
                BufferedImage.TYPE_INT_RGB);
        Graphics2D g = dst.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, dst.getWidth(), dst.getHeight());
            g.drawImage(src, 0, 0, null);
        } finally {
            g.dispose();
        }
        return dst;
    }

    private static void hints(Graphics2D g) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
                RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
    }

    // ---------------------------------------------------------------- 工具

    private static boolean samePath(Path a, Path b) {
        return a.toAbsolutePath().normalize().equals(b.toAbsolutePath().normalize());
    }

    private static Path defaultOut(Path in) {
        String name = in.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String ext = dot > 0 ? name.substring(dot) : ".png";
        String stem = dot > 0 ? name.substring(0, dot) : name;
        return in.resolveSibling(stem + "_wm" + ext);
    }

    private static String ext(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }

    private static Color parseColor(String s) {
        String v = s.trim();
        if (v.startsWith("#")) {
            String hex = v.substring(1);
            if (hex.length() == 6) {
                return new Color(Integer.parseInt(hex, 16));
            }
            if (hex.length() == 8) {          // #AARRGGBB
                long n = Long.parseLong(hex, 16);
                return new Color((int) (n & 0xFFFFFF));
            }
        }
        if ("white".equalsIgnoreCase(v)) return Color.WHITE;
        if ("black".equalsIgnoreCase(v)) return Color.BLACK;
        if ("red".equalsIgnoreCase(v)) return Color.RED;
        if ("gray".equalsIgnoreCase(v) || "grey".equalsIgnoreCase(v)) return Color.GRAY;
        fail("无法识别的颜色：" + s + "（示例：#FF0000、#333333、white、black）");
        return Color.WHITE;
    }

    private static int luminance(Color c) {
        return (int) (0.299 * c.getRed() + 0.587 * c.getGreen() + 0.114 * c.getBlue());
    }

    private static float parseFloat(String s, String flag) {
        try {
            return Float.parseFloat(s);
        } catch (NumberFormatException e) {
            fail(flag + " 需要数字，收到：" + s);
            return 0f;
        }
    }

    private static String need(String[] args, int i, String flag) {
        if (i >= args.length) fail(flag + " 缺少参数值");
        return args[i];
    }

    private static void fail(String msg) {
        throw new UserError(msg);
    }

    private static final class UserError extends RuntimeException {
        UserError(String m) { super(m); }
    }

    // ---------------------------------------------------------------- 自检示例

    private static void runDemo(Opt o) throws IOException {
        int w = 1200, h = 760;
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            hints(g);
            g.setPaint(new GradientPaint(0, 0, new Color(0x2B5876), w, h, new Color(0x4E4376)));
            g.fillRect(0, 0, w, h);
            g.setColor(new Color(255, 255, 255, 40));
            for (int i = 0; i < 7; i++) {
                g.fillOval(80 + i * 160, 60 + (i % 3) * 90, 180, 180);
            }
            g.setColor(new Color(0xF5A623));
            g.fillRoundRect(120, 430, 320, 150, 24, 24);
            g.setColor(new Color(0x50E3C2));
            g.fillRoundRect(760, 250, 300, 300, 24, 24);
            g.setColor(Color.WHITE);
            Font f = resolveFont(null, 46f, Font.BOLD);
            g.setFont(f);
            g.drawString("示例图片  Example Image", 110, 180);
            g.setFont(f.deriveFont(Font.PLAIN, 24f));
            g.drawString("用于验证水印效果 / 1200 x 760", 110, 230);
        } finally {
            g.dispose();
        }
        Path src = Files.createTempFile("wm-demo-src-", ".png");
        ImageIO.write(img, "png", src.toFile());
        Path out = (o.out == null) ? Paths.get("watermark-demo.png") : o.out;
        try {
            process(src, out, o);
            System.out.println("自检完成，水印文字：" + o.text.replace("\n", " / "));
        } finally {
            Files.deleteIfExists(src);
        }
    }

    // ---------------------------------------------------------------- 帮助

    private static void usage() {
        System.out.println("图片文字水印工具（纯 JDK，无需第三方依赖）\n");
        System.out.println("用法： java ImageWatermark <图片路径|图片目录> [水印文字] [选项]");
        System.out.println("      不传水印文字时，自动读取程序同目录的 " + DEFAULT_TEXT_FILE + "（可写多行）");
        System.out.println("      默认效果：斜向(-30°)铺满整图、红色半透明水印\n");
        System.out.println("选项：");
        System.out.println("  --text <文字>        本次水印文字，覆盖默认文件（也可直接作为第 2 个位置参数）");
        System.out.println("  --text-file <文件>   从指定文本文件读水印，UTF-8/GBK 自动识别；命令行中文乱码时用它");
        System.out.println("  -o, --out <路径>     单图=输出文件；目录=输出目录。默认 原名_wm.扩展名 / 目录_watermarked");
        System.out.println("  --pos <位置>         tl tc tr / ml mc mr / bl bc br / tile(铺满)，默认 tile");
        System.out.println("  --size <数字|auto>   字号(px)，默认 auto 按图片尺寸自适应");
        System.out.println("  --color <颜色>       #RRGGBB 或 white/black/red/gray，默认 #FF0000(红)");
        System.out.println("  --alpha <0~1>        不透明度，默认 铺满 0.34 / 单点 0.62");
        System.out.println("  --angle <角度>       旋转角度，默认 铺满 -30(斜向) / 单点 0");
        System.out.println("  --margin <数字|auto> 九宫格模式边距，默认 auto");
        System.out.println("  --gap <数字|auto>    平铺水印间距，默认 auto");
        System.out.println("  --font <名称|路径>   字体名或 .ttf/.ttc 文件，默认自动挑中文字体");
        System.out.println("  --outline            默认开启：描边，保证浅色/深色背景都看得清");
        System.out.println("  --no-outline         关闭描边");
        System.out.println("  --regular            常规字重（默认粗体）");
        System.out.println("  --demo               生成一张示例图并加水印，用于自检");
        System.out.println("  -h, --help           显示本帮助\n");
        System.out.println("示例：");
        System.out.println("  java ImageWatermark a.jpg                       <- 直接出默认效果(铺满/斜向/红字)");
        System.out.println("  java ImageWatermark a.jpg \"临时水印\"            <- 本次覆盖默认文字");
        System.out.println("  java ImageWatermark a.jpg --pos br               <- 改回右下角单点");
        System.out.println("  java ImageWatermark a.jpg --color #FFFFFF        <- 改回白字");
        System.out.println("  java ImageWatermark D:\\pics -o D:\\out --angle -20");
        System.out.println("  java ImageWatermark --demo\n");
        System.out.println("说明：改默认水印只需编辑 " + DEFAULT_TEXT_FILE + "，每行对应水印的一行；");
        System.out.println("      支持 jpg/jpeg/png/bmp/gif；gif 只保留首帧；");
        System.out.println("      带 EXIF 旋转信息的手机照片，请先旋转成正确方向再处理。");
    }

    // ---------------------------------------------------------------- 解析

    private static Opt parse(String[] args) throws IOException {
        Opt o = new Opt();
        List<String> positional = new ArrayList<String>();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (!a.startsWith("-")) {
                positional.add(a);
                continue;
            }
            String key = a.toLowerCase(Locale.ROOT);
            if (key.equals("-h") || key.equals("--help")) {
                o.help = true;
            } else if (key.equals("-o") || key.equals("--out")) {
                o.out = Paths.get(need(args, ++i, a));
            } else if (key.equals("--text")) {
                o.text = need(args, ++i, a);
                o.textExplicit = true;
            } else if (key.equals("--text-file")) {
                o.text = readTextFile(Paths.get(need(args, ++i, a)));
                o.textExplicit = true;
            } else if (key.equals("--pos")) {
                o.pos = need(args, ++i, a);
            } else if (key.equals("--size")) {
                o.sizeSpec = need(args, ++i, a);
            } else if (key.equals("--margin")) {
                o.marginSpec = need(args, ++i, a);
            } else if (key.equals("--gap")) {
                o.gapSpec = need(args, ++i, a);
            } else if (key.equals("--alpha")) {
                o.alphaSpec = need(args, ++i, a);
            } else if (key.equals("--angle")) {
                o.angleSpec = need(args, ++i, a);
            } else if (key.equals("--color")) {
                o.colorSpec = need(args, ++i, a);
            } else if (key.equals("--font")) {
                o.fontSpec = need(args, ++i, a);
            } else if (key.equals("--outline")) {
                o.outline = true;
            } else if (key.equals("--no-outline")) {
                o.outline = false;
            } else if (key.equals("--regular")) {
                o.bold = false;
            } else if (key.equals("--bold")) {
                o.bold = true;
            } else if (key.equals("--demo")) {
                o.demo = true;
            } else {
                fail("未知选项：" + a);
            }
        }
        if (o.demo) {
            // --demo 自带示例图、不需要输入路径：位置参数一律当作水印文字
            if (!positional.isEmpty() && !o.textExplicit) {
                o.text = String.join(" ", positional);
                o.textExplicit = true;
            }
        } else {
            if (!positional.isEmpty()) {
                o.input = Paths.get(positional.get(0));
            }
            if (positional.size() > 1 && !o.textExplicit) {
                o.text = positional.get(1);
                o.textExplicit = true;
            }
        }
        if (!o.textExplicit && !o.help) {
            loadDefaultText(o);
        }
        if (o.text == null || o.text.trim().isEmpty()) {
            fail("水印文字不能为空");
        }
        return o;
    }

    /** 未指定文字时，自动加载程序同目录的 watermark-text.txt。 */
    private static void loadDefaultText(Opt o) throws IOException {
        Path p = findDefaultTextFile();
        if (p == null) {
            System.out.println("[提示] 未找到 " + DEFAULT_TEXT_FILE
                    + "，使用内置默认文字：" + DEFAULT_TEXT);
            return;
        }
        String s = readTextFile(p);
        if (s.trim().isEmpty()) {
            System.out.println("[提示] " + DEFAULT_TEXT_FILE + " 是空文件，使用内置默认文字："
                    + DEFAULT_TEXT);
            return;
        }
        o.text = s;
        String preview = s.replace("\n", " / ");
        if (preview.length() > 70) preview = preview.substring(0, 70) + "...";
        System.out.println("[水印文字] 默认读取 " + p.toAbsolutePath() + "：" + preview);
    }

    /** 依次在脚本目录、class 目录及其上级、当前工作目录中查找默认文字文件。 */
    private static Path findDefaultTextFile() {
        List<Path> candidates = new ArrayList<Path>();
        String home = System.getProperty("wm.home");
        if (home != null && !home.isEmpty()) {
            candidates.add(Paths.get(home).resolve(DEFAULT_TEXT_FILE));
        }
        try {
            Path loc = Paths.get(ImageWatermark.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI());
            Path dir = Files.isDirectory(loc) ? loc : loc.getParent();
            if (dir != null) {
                candidates.add(dir.resolve(DEFAULT_TEXT_FILE));
                if (dir.getParent() != null) {
                    candidates.add(dir.getParent().resolve(DEFAULT_TEXT_FILE));
                }
            }
        } catch (Exception ignore) {
            // 定位失败时继续用后面的候选路径
        }
        candidates.add(Paths.get(DEFAULT_TEXT_FILE));       // 当前工作目录
        for (Path p : candidates) {
            if (Files.isRegularFile(p)) return p;
        }
        return null;
    }

    /** 水印文字文件：优先 UTF-8，遇到 ANSI/GBK 保存的记事本文件自动回退。 */
    private static String readTextFile(Path p) throws IOException {
        byte[] b = Files.readAllBytes(p);
        String s;
        try {
            s = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(b)).toString();
        } catch (CharacterCodingException e) {
            s = new String(b, Charset.forName("GBK"));
        }
        if (s.startsWith("\uFEFF")) s = s.substring(1);       // 去掉 BOM
        return s.replaceAll("\\s+$", "");
    }
}
