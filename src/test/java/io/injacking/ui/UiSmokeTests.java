package io.injacking.ui;

import javax.imageio.ImageIO;
import javax.swing.*;
import javax.swing.tree.TreePath;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;

/** Optional Swing integration checks. Requires a desktop; never controls other applications. */
public final class UiSmokeTests {
    private static int passed;

    public static void main(String[] args) throws Exception {
        if (GraphicsEnvironment.isHeadless()) throw new IllegalStateException("UI 검증은 데스크톱 환경에서 실행하세요.");
        Path output = Path.of(args.length == 0 ? "work/verification/ui" : args[0]);
        Files.createDirectories(output);
        AppFrame frame = edt(() -> {
            UIManager.setLookAndFeel(UIManager.getCrossPlatformLookAndFeelClassName());
            AppFrame.configureTheme();
            AppFrame value = new AppFrame();
            value.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
            value.setVisible(true);
            return value;
        });
        Path encoded = Files.createTempFile("injacking-ui-", ".xml");
        try {
            check("처음에는 코드 비교 영역을 숨김", edt(() -> visible(frame, CodeView.class).isEmpty()));
            capture(frame, output.resolve("01-empty.png"));
            edt(() -> { frame.loadPath(Path.of("samples/vulnerable")); return null; });
            waitForScan(frame);
            JTable table = edt(() -> first(frame, JTable.class));
            check("취약 샘플의 검토 항목 5개 표시", edt(() -> table.getRowCount() == 5));
            check("선택 항목의 원본과 수정 예시 표시", edt(() -> visible(frame, CodeView.class).size() == 2));
            capture(frame, output.resolve("02-review.png"));

            JTextField search = edt(() -> first(frame, JTextField.class));
            edt(() -> { search.setText("MYBATIS"); return null; });
            check("검색으로 MyBatis 항목만 표시", edt(() -> table.getRowCount() == 3));
            edt(() -> { search.setText("no-such-result"); return null; });
            check("빈 검색 결과에 이전 코드가 남지 않음", edt(() -> table.getRowCount() == 0 && visible(frame, CodeView.class).isEmpty()));
            edt(() -> { search.setText(""); return null; });

            edt(() -> {
                JTree tree = first(frame, JTree.class);
                for (int row = 0; row < tree.getRowCount(); row++) {
                    TreePath path = tree.getPathForRow(row);
                    if (path.getLastPathComponent().toString().startsWith("ProductSearchRepository.java")) {
                        tree.setSelectionPath(path);
                        return null;
                    }
                }
                throw new AssertionError("샘플 파일이 트리에 없습니다.");
            });
            check("파일 선택으로 결과 필터링", edt(() -> table.getRowCount() == 1));
            edt(() -> { first(frame, JTree.class).setSelectionRow(0); return null; });
            check("전체 파일로 돌아오면 결과 복원", edt(() -> table.getRowCount() == 5));

            edt(() -> { button(frame, "비교 확대").doClick(0); return null; });
            check("비교 확대 시 부가 영역 숨김", edt(() -> !button(frame, "프로젝트 열기").isShowing() && visible(frame, CodeView.class).size() == 2));
            capture(frame, output.resolve("03-focus.png"));
            edt(() -> {
                frame.getRootPane().getActionMap().get("leaveComparisonFocus").actionPerformed(null);
                return null;
            });
            check("확대에서 원래 화면으로 복원", edt(() -> button(frame, "프로젝트 열기").isShowing()));
            edt(() -> { frame.setSize(1040, 700); frame.validate(); return null; });
            check("최소 창 크기에서도 주요 버튼 표시", edt(() -> buttonsFit(frame)));
            capture(frame, output.resolve("04-small.png"));
            edt(() -> { frame.setSize(1320, 850); frame.loadPath(Path.of("samples/safe")); return null; });
            waitForScan(frame);
            check("안전 샘플은 0건이며 이전 코드를 숨김", edt(() -> table.getRowCount() == 0 && visible(frame, CodeView.class).isEmpty()));
            capture(frame, output.resolve("05-clean.png"));

            Files.writeString(encoded, "<mapper><select id=\"x\">SELECT * FROM products WHERE a='${a}' AND b='&#36;{b}'</select></mapper>");
            edt(() -> { frame.loadPath(encoded); return null; });
            waitForScan(frame);
            edt(() -> { button(frame, "검사 알림 1").doClick(0); return null; });
            check("부분 분석 알림을 열 수 있음", edt(() -> visible(frame, JTabbedPane.class).get(0).getSelectedIndex() == 3));
            check("인코딩된 치환의 분석 한계를 표시", edt(() -> visible(frame, JTextArea.class).stream().anyMatch(t -> t.getText().contains("원문 위치를 특정하지 못한"))));
            capture(frame, output.resolve("06-issues.png"));

            edt(() -> {
                frame.loadPath(Path.of("samples/vulnerable"));
                button(frame, "검사 중지").doClick(0);
                return null;
            });
            waitForScan(frame);
            check("검사 중지를 완료나 안전 판정으로 표시하지 않음", edt(() -> all(frame, JLabel.class).stream().anyMatch(l -> l.getText().contains("중지됨 · 부분 결과"))));

            if (args.length > 1) {
                Path large = Path.of(args[1]);
                int expected = args.length > 2 ? Integer.parseInt(args[2]) : 4000;
                edt(() -> { frame.loadPath(large); return null; });
                waitForScan(frame);
                check("대규모 프로젝트의 전체 결과 표시", edt(() -> table.getRowCount() == expected));
                check("대규모 파일 트리는 필요한 폴더만 펼침", edt(() -> !first(frame, JTree.class).isExpanded(1)));
                edt(() -> {
                    int last = table.getRowCount() - 1;
                    table.setRowSelectionInterval(last, last);
                    table.scrollRectToVisible(table.getCellRect(last, 0, true));
                    return null;
                });
                check("대규모 결과의 마지막 항목도 코드 비교 가능", edt(() -> visible(frame, CodeView.class).size() == 2));
                capture(frame, output.resolve("07-large.png"));
                edt(() -> { search.setText("module0000"); return null; });
                check("대규모 결과에서도 모듈 검색 가능", edt(() -> table.getRowCount() == 8));
            }
            System.out.println("UI Result: " + passed + " passed");
        } finally {
            Files.deleteIfExists(encoded);
            edt(() -> { frame.dispose(); return null; });
        }
    }

    private static void waitForScan(AppFrame frame) throws Exception {
        long end = System.nanoTime() + 15_000_000_000L;
        while (!edt(() -> button(frame, "재검사").isEnabled())) {
            if (System.nanoTime() > end) throw new AssertionError("검사가 제한 시간 안에 끝나지 않았습니다.");
            Thread.sleep(40);
        }
    }

    private static void capture(AppFrame frame, Path output) throws Exception {
        BufferedImage image = edt(() -> {
            frame.validate();
            JComponent root = (JComponent) frame.getContentPane();
            BufferedImage result = new BufferedImage(root.getWidth(), root.getHeight(), BufferedImage.TYPE_INT_RGB);
            Graphics2D g = result.createGraphics();
            root.paintAll(g);
            g.dispose();
            return result;
        });
        ImageIO.write(image, "png", output.toFile());
    }

    private static boolean buttonsFit(AppFrame frame) {
        Rectangle root = frame.getContentPane().getBounds();
        for (JButton button : visible(frame, JButton.class)) {
            if (button.getText() == null || button.getText().isBlank()) continue;
            Rectangle bounds = SwingUtilities.convertRectangle(button.getParent(), button.getBounds(), frame.getContentPane());
            if (bounds.x < 0 || bounds.y < 0 || bounds.getMaxX() > root.width || bounds.getMaxY() > root.height) return false;
        }
        return true;
    }

    private static JButton button(Container root, String text) {
        return all(root, JButton.class).stream().filter(b -> text.equals(b.getText())).findFirst().orElseThrow(() -> new AssertionError("버튼 없음: " + text));
    }
    private static <T extends Component> T first(Container root, Class<T> type) { return all(root, type).get(0); }
    private static <T extends Component> List<T> visible(Container root, Class<T> type) { return all(root, type).stream().filter(Component::isShowing).toList(); }
    private static <T extends Component> List<T> all(Container root, Class<T> type) {
        List<T> result = new ArrayList<>();
        for (Component child : root.getComponents()) {
            if (type.isInstance(child)) result.add(type.cast(child));
            if (child instanceof Container container) result.addAll(all(container, type));
        }
        return result;
    }
    private static <T> T edt(Callable<T> action) throws Exception {
        FutureTask<T> task = new FutureTask<>(action);
        SwingUtilities.invokeAndWait(task);
        return task.get();
    }
    private static void check(String name, boolean condition) {
        if (!condition) throw new AssertionError(name);
        passed++;
        System.out.println("PASS " + name);
    }
}
