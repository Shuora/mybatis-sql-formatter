import java.awt.AWTException;
import java.awt.Dimension;
import java.awt.GraphicsDevice;
import java.awt.GraphicsEnvironment;
import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.image.BufferedImage;
import java.io.File;
import java.lang.reflect.Field;
import java.util.Arrays;
import javax.imageio.ImageIO;

/**
 * Minimal GUI automation / evidence tool for issue #37 (MBC GUI E2E,
 * see {@code docs/research/mbc-coexistence-e2e.md} §9).
 *
 * Runs on the bundled JBR (no third-party dependencies). It uses only {@link java.awt.Robot},
 * so it works under an Xvfb virtual display without xdotool / xwd / scrot / imagemagick.
 *
 * Usage (compile once with the JBR {@code javac}, run against {@code DISPLAY=:99}):
 * <pre>
 *   RobotShot info                            screen size / headless / devices
 *   RobotShot shot &lt;png&gt; [x y w h]         full-screen or rectangle capture
 *   RobotShot click &lt;x&gt; &lt;y&gt; [button]       left (or 2 = middle) click
 *   RobotShot key &lt;VK_NAME&gt;                  press+release one key, e.g. ENTER, ESC, TAB, SPACE
 *   RobotShot shortcut &lt;VK1&gt; &lt;VK2&gt; ...      chord press/release, e.g. CONTROL ALT L
 *   RobotShot type &lt;text&gt;                    plain ASCII text via keyPress per char
 *   RobotShot wait &lt;seconds&gt;                 sleep
 * </pre>
 * VK names are {@link KeyEvent} constants without the {@code VK_} prefix
 * ({@code CONTROL, ALT, SHIFT, ENTER, ESC, TAB, SPACE, L, A, ...}).
 */
public final class RobotShot {

    private static Robot robot;

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            System.err.println("missing command");
            System.exit(2);
        }
        robot = new Robot();
        robot.setAutoDelay(60);
        String cmd = args[0];
        switch (cmd) {
            case "info": info(); break;
            case "shot": shot(args); break;
            case "click": click(args); break;
            case "key": key(args); break;
            case "shortcut": shortcut(args); break;
            case "type": type(args); break;
            case "wait": waitSec(args); break;
            default:
                System.err.println("unknown command: " + cmd);
                System.exit(2);
        }
    }

    private static void info() {
        GraphicsEnvironment ge = GraphicsEnvironment.getLocalGraphicsEnvironment();
        Dimension d = Toolkit.getDefaultToolkit().getScreenSize();
        System.out.println("headless=" + GraphicsEnvironment.isHeadless());
        System.out.println("screenSize=" + d.width + "x" + d.height);
        for (GraphicsDevice dev : ge.getScreenDevices()) {
            System.out.println("device=" + dev.getIDstring());
        }
    }

    private static void shot(String[] args) throws Exception {
        if (args.length < 2) { System.err.println("shot <png> [x y w h]"); System.exit(2); }
        Rectangle r;
        if (args.length >= 6) {
            int x = Integer.parseInt(args[2]);
            int y = Integer.parseInt(args[3]);
            int w = Integer.parseInt(args[4]);
            int h = Integer.parseInt(args[5]);
            r = new Rectangle(x, y, w, h);
        } else {
            Dimension d = Toolkit.getDefaultToolkit().getScreenSize();
            r = new Rectangle(0, 0, d.width, d.height);
        }
        BufferedImage img = robot.createScreenCapture(r);
        File out = new File(args[1]);
        File parent = out.getParentFile();
        if (parent != null) parent.mkdirs();
        ImageIO.write(img, "png", out);
        System.out.println("saved=" + out.getAbsolutePath() + " size=" + img.getWidth() + "x" + img.getHeight()
                + " bytes=" + out.length());
    }

    private static void click(String[] args) throws AWTException {
        int x = Integer.parseInt(args[1]);
        int y = Integer.parseInt(args[2]);
        int button = args.length >= 4 ? Integer.parseInt(args[3]) : 1;
        robot.mouseMove(x, y);
        robot.delay(120);
        int mask = button == 2 ? InputEvent.BUTTON2_DOWN_MASK : InputEvent.BUTTON1_DOWN_MASK;
        robot.mousePress(mask);
        robot.mouseRelease(mask);
        System.out.println("clicked=" + x + "," + y + " button=" + button);
    }

    private static void key(String[] args) throws Exception {
        int vk = vk(args[1]);
        robot.keyPress(vk);
        robot.keyRelease(vk);
        System.out.println("key=" + args[1]);
    }

    private static void shortcut(String[] args) throws Exception {
        if (args.length < 2) { System.err.println("shortcut <VK1> ..."); System.exit(2); }
        int[] vks = new int[args.length - 1];
        for (int i = 1; i < args.length; i++) vks[i - 1] = vk(args[i]);
        for (int vk : vks) robot.keyPress(vk);
        for (int i = vks.length - 1; i >= 0; i--) robot.keyRelease(vks[i]);
        System.out.println("shortcut=" + String.join("+", Arrays.copyOfRange(args, 1, args.length)));
    }

    private static void type(String[] args) throws Exception {
        if (args.length < 2) { System.err.println("type <text>"); System.exit(2); }
        String text = args[1];
        for (char c : text.toCharArray()) {
            int vk = charToVk(c);
            boolean shift = Character.isUpperCase(c);
            if (shift) robot.keyPress(KeyEvent.VK_SHIFT);
            robot.keyPress(vk);
            robot.keyRelease(vk);
            if (shift) robot.keyRelease(KeyEvent.VK_SHIFT);
            robot.delay(30);
        }
        System.out.println("typed=" + text.length() + " chars");
    }

    private static void waitSec(String[] args) throws InterruptedException {
        double s = args.length >= 2 ? Double.parseDouble(args[1]) : 1;
        Thread.sleep((long) (s * 1000));
        System.out.println("waited=" + s + "s");
    }

    private static int vk(String name) throws Exception {
        String n = name.toUpperCase();
        if (n.equals("ESC")) n = "ESCAPE";
        Field f = KeyEvent.class.getField("VK_" + n);
        return f.getInt(null);
    }

    private static int charToVk(char c) {
        char up = Character.toUpperCase(c);
        if (up >= 'A' && up <= 'Z') return KeyEvent.VK_A + (up - 'A');
        if (up >= '0' && up <= '9') return KeyEvent.VK_0 + (up - '0');
        switch (c) {
            case ' ': return KeyEvent.VK_SPACE;
            case '.': return KeyEvent.VK_PERIOD;
            case ',': return KeyEvent.VK_COMMA;
            case '-': return KeyEvent.VK_MINUS;
            case '/': return KeyEvent.VK_SLASH;
            case ':': return KeyEvent.VK_SEMICOLON;
            case ';': return KeyEvent.VK_SEMICOLON;
            case '(': return KeyEvent.VK_LEFT_PARENTHESIS;
            case ')': return KeyEvent.VK_RIGHT_PARENTHESIS;
            case '_': return KeyEvent.VK_MINUS;
            case '=': return KeyEvent.VK_EQUALS;
            case '"': return KeyEvent.VK_QUOTE;
            case '\n': return KeyEvent.VK_ENTER;
            default: return KeyEvent.VK_UNDEFINED;
        }
    }
}
