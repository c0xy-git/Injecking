package io.injacking.ui;

import io.injacking.DemoProject;
import io.injacking.analysis.ProjectScanner;
import io.injacking.model.*;
import io.injacking.report.ReportExporter;

import javax.swing.*;
import javax.swing.border.Border;
import javax.swing.border.EmptyBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.tree.DefaultMutableTreeNode;
import javax.swing.tree.DefaultTreeCellRenderer;
import javax.swing.tree.DefaultTreeModel;
import javax.swing.tree.TreePath;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Swing shell; scanners run on a worker and all view mutations stay on the EDT. */
public final class AppFrame extends JFrame {
    private final JButton directoryButton = Theme.button("프로젝트 열기", true);
    private final JButton fileButton = Theme.button("파일 열기", false);
    private final JButton demoButton = Theme.button("데모 실행", false);
    private final JButton scanButton = Theme.button("재검사", false);
    private final JButton cancelButton = Theme.button("검사 중지", false);
    private final JButton exportButton = Theme.button("내보내기", false);
    private final JButton copyButton = Theme.button("수정 예시 복사", false);
    private final JButton openButton = Theme.button("원본 열기", false);
    private final JButton focusButton = Theme.button("비교 확대", false);
    private final JLabel targetLabel = Theme.label("선택한 프로젝트가 없습니다", 12, Theme.MUTED);
    private final JLabel statusLabel = Theme.label("프로젝트를 열어 검사를 시작하세요.", 12, Theme.MUTED);
    private final JLabel findingsLabel = Theme.label("검토할 항목", 15, Theme.INK);
    private final JLabel detailTitle = Theme.label("항목을 선택하면 코드와 수정 예시를 비교합니다.", 14, Theme.INK);
    private final JLabel detailLocation = Theme.label("검색 조건에는 바인딩을, 정렬 항목에는 허용 값 매핑을 적용하세요.", 11, Theme.MUTED);
    private final JLabel filesStat = Theme.label("—", 13, Theme.INK);
    private final JLabel findingsStat = Theme.label("—", 13, Theme.INK);
    private final JButton issueLink = new JButton("검사 알림 0");
    private final JTextField searchField = new JTextField(18);
    private final JProgressBar progress = new JProgressBar();
    private final FindingsModel findingsModel = new FindingsModel();
    private final JTable findingsTable = new JTable(findingsModel);
    private final JTree fileTree = new JTree(new DefaultMutableTreeNode(new FileNode("프로젝트를 선택하세요", null)));
    private final CodeView original = new CodeView("현재 코드", Color.WHITE, Theme.CURRENT_HEADER, Theme.HIGH_INK);
    private final CodeView suggested = new CodeView("수정 예시", Theme.SOFT, Theme.SUGGESTION_HEADER, Theme.SUGGESTION_INK);
    private final CodeView source = new CodeView("소스 문맥 · 표시된 줄을 검토하세요", Color.WHITE, Theme.SOURCE_HEADER, Theme.WARNING_INK);
    private final JTextArea explanation = new JTextArea();
    private final JTextArea issuesArea = new JTextArea();
    private final JTabbedPane detailTabs = new JTabbedPane();
    private final CardLayout resultsCards = new CardLayout();
    private final JPanel resultsBody = Theme.panel(resultsCards, Color.WHITE);
    private final JLabel emptyTitle = Theme.label("검토할 코드를 열어주세요", 21, Theme.INK);
    private final JLabel emptyText = Theme.label("프로젝트 폴더 또는 Java · XML 파일을 선택하세요.", 13, Theme.MUTED);
    private final AtomicBoolean cancellation = new AtomicBoolean();
    private ScanReport report;
    private Path target;
    private Path selectedFile;
    private Finding selectedFinding;
    private SwingWorker<ScanReport, String> worker;
    private boolean rebuildingTree;
    private JPanel sidebarPanel;
    private JPanel topPanel;
    private JPanel resultsPanel;
    private JPanel detailsPanel;
    private JPanel summaryPanel;
    private JPanel resultsToolbar;
    private JSplitPane verticalSplit;
    private boolean comparisonFocused;
    private int savedDividerLocation = 260;

    public static void configureTheme() { Theme.install(); }

    public AppFrame() {
        super("INJACKING · SQL Injection 코드 검토");
        setDefaultCloseOperation(WindowConstants.EXIT_ON_CLOSE);
        setMinimumSize(new Dimension(1040, 700));
        setSize(1320, 850);
        setLocationRelativeTo(null);
        getContentPane().setBackground(Theme.BG);
        setLayout(new BorderLayout());
        sidebarPanel = buildSidebar();
        add(sidebarPanel, BorderLayout.WEST);
        add(buildWorkspace(), BorderLayout.CENTER);
        bindActions();
        setBusy(false);
        clearDetails();
    }

    /** Select and scan a path, for the command line or an embedding application. */
    public void loadPath(Path path) {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(() -> loadPath(path));
            return;
        }
        if (worker != null && !worker.isDone()) return;
        target = path.toAbsolutePath().normalize();
        targetLabel.setText(target.toString());
        targetLabel.setToolTipText(target.toString());
        startScan();
    }

    private JPanel buildSidebar() {
        JPanel sidebar = Theme.panel(new BorderLayout(0, 32), Theme.NAV);
        sidebar.setPreferredSize(new Dimension(196, 0));
        sidebar.setBorder(new EmptyBorder(28, 16, 20, 12));
        JPanel branding = Theme.panel(new GridLayout(0, 1, 0, 8), Theme.NAV);
        JLabel mark = Theme.label("INJACKING", 20, Color.WHITE);
        mark.setFont(Theme.font(Font.BOLD, 20));
        branding.add(mark);
        branding.add(Theme.label("SQL 코드 검토", 11, Theme.NAV_MUTED));
        sidebar.add(branding, BorderLayout.NORTH);
        JPanel explorer = Theme.panel(new BorderLayout(0, 14), Theme.NAV);
        JPanel explorerHeading = Theme.panel(new BorderLayout(), Theme.NAV);
        explorerHeading.add(Theme.label("파일", 12, Theme.NAV_MUTED), BorderLayout.WEST);
        JButton all = new JButton("전체");
        all.setFont(Theme.font(Font.PLAIN, 11));
        all.setForeground(Theme.NAV_TEXT);
        all.setBorder(null);
        all.setOpaque(false);
        all.setContentAreaFilled(false);
        all.addActionListener(e -> { fileTree.setSelectionRow(0); selectedFile = null; applyFilters(); });
        explorerHeading.add(all, BorderLayout.EAST);
        explorer.add(explorerHeading, BorderLayout.NORTH);
        fileTree.setBackground(Theme.NAV);
        fileTree.setForeground(Theme.NAV_TEXT);
        fileTree.setFont(Theme.font(Font.PLAIN, 11));
        fileTree.setRowHeight(28);
        fileTree.setRootVisible(true);
        fileTree.setShowsRootHandles(true);
        DefaultTreeCellRenderer renderer = new DefaultTreeCellRenderer() {
            @Override public Component getTreeCellRendererComponent(JTree tree, Object value, boolean selected, boolean expanded,
                                                                     boolean leaf, int row, boolean focused) {
                Component result = super.getTreeCellRendererComponent(tree, value, selected, expanded, leaf, row, focused);
                if (value instanceof DefaultMutableTreeNode node && node.getUserObject() instanceof FileNode file)
                    setToolTipText(file.path() == null ? file.label() : file.path().toString());
                return result;
            }
        };
        renderer.setBackgroundNonSelectionColor(Theme.NAV);
        renderer.setBackgroundSelectionColor(new Color(60, 60, 60));
        renderer.setTextNonSelectionColor(Theme.NAV_TEXT);
        renderer.setTextSelectionColor(Color.WHITE);
        renderer.setBorderSelectionColor(new Color(60, 60, 60));
        renderer.setLeafIcon(null);
        renderer.setOpenIcon(null);
        renderer.setClosedIcon(null);
        renderer.putClientProperty("html.disable", Boolean.TRUE);
        fileTree.setCellRenderer(renderer);
        ToolTipManager.sharedInstance().registerComponent(fileTree);
        JScrollPane treeScroll = new JScrollPane(fileTree);
        Theme.scrollPane(treeScroll, Theme.NAV);
        treeScroll.setBackground(Theme.NAV);
        treeScroll.getViewport().setBackground(Theme.NAV);
        explorer.add(treeScroll, BorderLayout.CENTER);
        sidebar.add(explorer, BorderLayout.CENTER);
        JPanel notes = Theme.panel(new BorderLayout(0, 12), Theme.NAV);
        notes.add(demoButton, BorderLayout.NORTH);
        notes.add(Theme.label("이 컴퓨터에서 분석합니다", 10, Theme.NAV_MUTED), BorderLayout.SOUTH);
        sidebar.add(notes, BorderLayout.SOUTH);
        return sidebar;
    }

    private JPanel buildWorkspace() {
        JPanel workspace = Theme.panel(new BorderLayout(0, 16), Theme.BG);
        workspace.setBorder(new EmptyBorder(24, 22, 14, 22));
        JPanel top = Theme.panel(new BorderLayout(0, 12), Theme.BG);
        topPanel = top;
        JPanel header = Theme.panel(new BorderLayout(12, 8), Theme.BG);
        JLabel title = Theme.label("코드 검토", 24, Theme.INK);
        title.setFont(Theme.font(Font.BOLD, 24));
        header.add(title, BorderLayout.WEST);
        JPanel actions = Theme.panel(new FlowLayout(FlowLayout.RIGHT, 6, 5), Theme.BG);
        actions.add(directoryButton);
        actions.add(fileButton);
        actions.add(scanButton);
        actions.add(cancelButton);
        header.add(actions, BorderLayout.EAST);
        JPanel targetBar = Theme.panel(new BorderLayout(10, 0), Color.WHITE);
        targetBar.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(Theme.LINE), new EmptyBorder(11, 12, 11, 12)));
        targetBar.add(Theme.label("검사 대상", 11, Theme.MUTED), BorderLayout.WEST);
        targetLabel.setMinimumSize(new Dimension(0, 16));
        targetBar.add(targetLabel, BorderLayout.CENTER);
        header.add(targetBar, BorderLayout.SOUTH);
        top.add(header, BorderLayout.NORTH);
        JPanel stats = Theme.panel(new FlowLayout(FlowLayout.LEFT, 8, 2), Theme.BG);
        summaryPanel = stats;
        stats.add(Theme.label("검사 파일", 12, Theme.MUTED));
        stats.add(filesStat);
        stats.add(Theme.label("   /   검토 항목", 12, Theme.MUTED));
        stats.add(findingsStat);
        stats.add(Theme.label("   /   ", 12, Theme.MUTED));
        issueLink.setForeground(Theme.MUTED);
        issueLink.setFont(Theme.font(Font.PLAIN, 12));
        issueLink.setContentAreaFilled(false);
        issueLink.setBorder(null);
        issueLink.setHorizontalAlignment(SwingConstants.LEFT);
        issueLink.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        issueLink.addActionListener(e -> { setDetailsVisible(true); detailTabs.setSelectedIndex(3); });
        stats.add(issueLink);
        stats.setVisible(false);
        top.add(stats, BorderLayout.SOUTH);
        workspace.add(top, BorderLayout.NORTH);
        resultsPanel = buildResults();
        detailsPanel = buildDetails();
        JSplitPane vertical = new JSplitPane(JSplitPane.VERTICAL_SPLIT, resultsPanel, null);
        verticalSplit = vertical;
        vertical.setBorder(null);
        vertical.setOpaque(false);
        vertical.setDividerSize(0);
        vertical.setResizeWeight(0.0);
        vertical.setContinuousLayout(true);
        vertical.setDividerLocation(savedDividerLocation);
        workspace.add(vertical, BorderLayout.CENTER);
        JPanel footer = Theme.panel(new BorderLayout(12, 0), Theme.BG);
        progress.setPreferredSize(new Dimension(110, 5));
        progress.setForeground(Theme.INK);
        progress.setBackground(Theme.LINE);
        progress.setBorderPainted(false);
        footer.add(statusLabel, BorderLayout.CENTER);
        footer.add(progress, BorderLayout.EAST);
        workspace.add(footer, BorderLayout.SOUTH);
        return workspace;
    }

    private JPanel buildResults() {
        JPanel result = Theme.panel(new BorderLayout(), Color.WHITE);
        result.setMinimumSize(new Dimension(0, 115));
        result.setBorder(BorderFactory.createLineBorder(Theme.LINE));
        JPanel toolbar = Theme.panel(new BorderLayout(12, 0), Color.WHITE);
        resultsToolbar = toolbar;
        toolbar.setVisible(false);
        toolbar.setBorder(new EmptyBorder(9, 14, 9, 14));
        findingsLabel.setFont(Theme.font(Font.BOLD, 14));
        toolbar.add(findingsLabel, BorderLayout.WEST);
        JPanel filters = Theme.panel(new FlowLayout(FlowLayout.RIGHT, 8, 0), Color.WHITE);
        searchField.setFont(Theme.font(Font.PLAIN, 12));
        searchField.setPreferredSize(new Dimension(165, 30));
        searchField.setToolTipText("규칙, 파일명, 설명으로 결과 검색");
        searchField.getAccessibleContext().setAccessibleName("검토 항목 검색");
        searchField.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(Theme.LINE), new EmptyBorder(6, 8, 6, 8)));
        filters.add(Theme.label("검색", 11, Theme.MUTED));
        filters.add(searchField);
        filters.add(exportButton);
        toolbar.add(filters, BorderLayout.CENTER);
        result.add(toolbar, BorderLayout.NORTH);
        findingsTable.setRowHeight(36);
        findingsTable.setFont(Theme.font(Font.PLAIN, 12));
        findingsTable.setForeground(Theme.INK);
        findingsTable.setSelectionBackground(Theme.REVIEW_SELECTED);
        findingsTable.setSelectionForeground(Theme.REVIEW_INK);
        findingsTable.setGridColor(Theme.BG);
        findingsTable.setShowVerticalLines(false);
        findingsTable.setIntercellSpacing(new Dimension(0, 1));
        findingsTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        findingsTable.getTableHeader().setFont(Theme.font(Font.BOLD, 11));
        findingsTable.getTableHeader().setBackground(Theme.BG);
        findingsTable.getTableHeader().setForeground(Theme.MUTED);
        findingsTable.getTableHeader().setPreferredSize(new Dimension(0, 28));
        findingsTable.getTableHeader().setReorderingAllowed(false);
        findingsTable.getColumnModel().getColumn(0).setMinWidth(72);
        findingsTable.getColumnModel().getColumn(0).setMaxWidth(85);
        findingsTable.getColumnModel().getColumn(1).setPreferredWidth(350);
        findingsTable.getColumnModel().getColumn(2).setPreferredWidth(310);
        findingsTable.setDefaultRenderer(Object.class, new FindingCellRenderer());
        JScrollPane scroll = new JScrollPane(findingsTable);
        Theme.scrollPane(scroll);
        scroll.getViewport().setBackground(Color.WHITE);
        resultsBody.add(scroll, "table");
        JPanel empty = Theme.panel(new GridBagLayout(), Color.WHITE);
        JPanel emptyCopy = Theme.panel(new GridLayout(0, 1, 0, 10), Color.WHITE);
        emptyTitle.setFont(Theme.font(Font.BOLD, 19));
        emptyTitle.setHorizontalAlignment(SwingConstants.CENTER);
        emptyText.setHorizontalAlignment(SwingConstants.CENTER);
        emptyCopy.add(emptyTitle);
        emptyCopy.add(emptyText);
        empty.add(emptyCopy);
        resultsBody.add(empty, "empty");
        resultsCards.show(resultsBody, "empty");
        result.add(resultsBody, BorderLayout.CENTER);
        return result;
    }

    private JPanel buildDetails() {
        JPanel details = Theme.panel(new BorderLayout(0, 8), Color.WHITE);
        details.setMinimumSize(new Dimension(0, 290));
        details.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(Theme.LINE), new EmptyBorder(14, 14, 12, 14)));
        JPanel header = Theme.panel(new BorderLayout(10, 0), Color.WHITE);
        JPanel labels = Theme.panel(new GridLayout(0, 1, 0, 4), Color.WHITE);
        detailTitle.setFont(Theme.font(Font.BOLD, 14));
        labels.add(detailTitle);
        labels.add(detailLocation);
        header.add(labels, BorderLayout.CENTER);
        JPanel buttons = Theme.panel(new FlowLayout(FlowLayout.RIGHT, 6, 0), Color.WHITE);
        buttons.add(openButton);
        buttons.add(copyButton);
        buttons.add(focusButton);
        details.add(header, BorderLayout.NORTH);
        detailTabs.setFont(Theme.font(Font.PLAIN, 12));
        Theme.tabs(detailTabs);
        JPanel comparison = Theme.panel(new BorderLayout(0, 8), Color.WHITE);
        comparison.setBorder(new EmptyBorder(8, 0, 0, 0));
        JSplitPane diff = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, original, suggested);
        diff.setResizeWeight(0.5);
        diff.setDividerLocation(0.5);
        diff.setDividerSize(7);
        diff.setBorder(null);
        diff.setContinuousLayout(true);
        diff.addComponentListener(new java.awt.event.ComponentAdapter() {
            public void componentResized(java.awt.event.ComponentEvent event) { diff.setDividerLocation(0.5); }
        });
        original.setMinimumSize(new Dimension(100, 80));
        suggested.setMinimumSize(new Dimension(100, 80));
        comparison.add(diff, BorderLayout.CENTER);
        detailTabs.addTab("코드 비교", comparison);
        configureProse(explanation);
        JScrollPane explanationScroll = new JScrollPane(explanation);
        Theme.scrollPane(explanationScroll);
        detailTabs.addTab("검토 근거", explanationScroll);
        detailTabs.addTab("소스", source);
        configureProse(issuesArea);
        JScrollPane issuesScroll = new JScrollPane(issuesArea);
        Theme.scrollPane(issuesScroll);
        detailTabs.addTab("검사 알림", issuesScroll);
        details.add(detailTabs, BorderLayout.CENTER);
        JPanel footer = Theme.panel(new BorderLayout(8, 0), Color.WHITE);
        footer.add(Theme.label("수정 예시는 검토 후 적용하세요.", 11, Theme.MUTED), BorderLayout.CENTER);
        footer.add(buttons, BorderLayout.EAST);
        details.add(footer, BorderLayout.SOUTH);
        return details;
    }

    private static void configureProse(JTextArea area) {
        area.setEditable(false);
        area.setLineWrap(true);
        area.setWrapStyleWord(true);
        area.setFont(Theme.font(Font.PLAIN, 13));
        area.setForeground(Theme.INK);
        area.setBackground(Color.WHITE);
        area.setBorder(new EmptyBorder(18, 18, 18, 18));
    }

    private void bindActions() {
        directoryButton.addActionListener(e -> choosePath(true));
        fileButton.addActionListener(e -> choosePath(false));
        scanButton.addActionListener(e -> startScan());
        demoButton.addActionListener(e -> {
            setBusy(true);
            statusLabel.setText("데모 프로젝트를 준비하는 중…");
            new SwingWorker<Path, Void>() {
                protected Path doInBackground() throws Exception { return DemoProject.create(); }
                protected void done() {
                    setBusy(false);
                    try { loadPath(get()); }
                    catch (Exception ex) { showError("데모를 불러오지 못했습니다.", ex); }
                }
            }.execute();
        });
        cancelButton.addActionListener(e -> {
            cancellation.set(true);
            cancelButton.setEnabled(false);
            statusLabel.setText("검사를 중지하는 중… 현재 파일 처리를 마무리합니다.");
        });
        searchField.getDocument().addDocumentListener(new DocumentListener() {
            public void insertUpdate(DocumentEvent e) { applyFilters(); }
            public void removeUpdate(DocumentEvent e) { applyFilters(); }
            public void changedUpdate(DocumentEvent e) { applyFilters(); }
        });
        fileTree.addTreeSelectionListener(e -> {
            if (rebuildingTree) return;
            Object node = fileTree.getLastSelectedPathComponent();
            selectedFile = node instanceof DefaultMutableTreeNode treeNode && treeNode.getUserObject() instanceof FileNode f ? f.path() : null;
            applyFilters();
        });
        findingsTable.getSelectionModel().addListSelectionListener(e -> {
            if (e.getValueIsAdjusting()) return;
            int row = findingsTable.getSelectedRow();
            if (row >= 0 && row < findingsModel.rows.size()) showFinding(findingsModel.rows.get(row));
            else clearDetails();
        });
        copyButton.addActionListener(e -> {
            if (selectedFinding == null) return;
            try {
                Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(selectedFinding.suggestedCode()), null);
                statusLabel.setText("수정 예시를 복사했습니다. 프로젝트에 맞게 검토·적용한 뒤 다시 검사하세요.");
            } catch (RuntimeException ex) { showError("클립보드에 복사하지 못했습니다.", ex); }
        });
        openButton.addActionListener(e -> openSelectedFile());
        exportButton.addActionListener(e -> exportReport());
        focusButton.addActionListener(e -> toggleComparisonFocus());
        focusButton.setToolTipText("상단 요약과 결과 목록을 접어 비교 영역을 확대합니다. Esc로 돌아갑니다.");
        getRootPane().getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke("ESCAPE"), "leaveComparisonFocus");
        getRootPane().getActionMap().put("leaveComparisonFocus", new AbstractAction() {
            public void actionPerformed(java.awt.event.ActionEvent e) { if (comparisonFocused) toggleComparisonFocus(); }
        });
    }

    private void choosePath(boolean directory) {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle(directory ? "검사할 Java 프로젝트 폴더" : "검사할 Java 또는 MyBatis XML 파일");
        chooser.setFileSelectionMode(directory ? JFileChooser.DIRECTORIES_ONLY : JFileChooser.FILES_ONLY);
        if (!directory) chooser.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter("Java / MyBatis XML", "java", "xml"));
        if (target != null) chooser.setCurrentDirectory((Files.isDirectory(target) ? target : target.getParent()).toFile());
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) loadPath(chooser.getSelectedFile().toPath());
    }

    private void startScan() {
        if (target == null || (worker != null && !worker.isDone())) return;
        if (comparisonFocused) toggleComparisonFocus();
        cancellation.set(false);
        report = null;
        findingsModel.rows = List.of();
        findingsModel.fireTableDataChanged();
        selectedFile = null;
        searchField.setText("");
        summaryPanel.setVisible(false);
        resultsToolbar.setVisible(false);
        fileTree.setModel(new DefaultTreeModel(new DefaultMutableTreeNode(new FileNode("파일을 찾고 있습니다…", null))));
        setBusy(true);
        selectedFinding = null;
        clearDetails();
        detailTabs.setSelectedIndex(0);
        statusLabel.setText("소스 파일을 탐색하는 중…");
        emptyTitle.setText("프로젝트를 검사하고 있습니다");
        emptyText.setText("SQL 실행 지점과 문자열이 구성되는 흐름을 확인합니다.");
        resultsCards.show(resultsBody, "empty");
        Path scanningTarget = target;
        worker = new SwingWorker<>() {
            protected ScanReport doInBackground() throws Exception {
                return new ProjectScanner().scan(scanningTarget, cancellation::get, this::publish);
            }
            protected void process(List<String> messages) {
                if (!messages.isEmpty() && !cancellation.get()) statusLabel.setText(messages.get(messages.size() - 1));
            }
            protected void done() {
                try { displayReport(get()); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); scanFailed(ex); }
                catch (ExecutionException ex) { scanFailed(ex.getCause()); }
                finally { setBusy(false); }
            }
        };
        worker.execute();
    }

    private void scanFailed(Throwable ex) {
        report = null;
        findingsModel.rows = List.of();
        findingsModel.fireTableDataChanged();
        filesStat.setText("—"); findingsStat.setText("—");
        summaryPanel.setVisible(false);
        resultsToolbar.setVisible(false);
        fileTree.setModel(new DefaultTreeModel(new DefaultMutableTreeNode(new FileNode("검사를 완료하지 못했습니다", null))));
        emptyTitle.setText("검사를 완료하지 못했습니다");
        emptyText.setText("파일 접근 권한과 Java 실행 환경을 확인한 뒤 다시 시도하세요.");
        resultsCards.show(resultsBody, "empty");
        statusLabel.setText("검사 실패 · " + safeMessage(ex));
        showError("프로젝트를 검사하지 못했습니다.", ex);
    }

    private void displayReport(ScanReport value) {
        report = value;
        target = value.root();
        targetLabel.setText(target.toString());
        targetLabel.setToolTipText(target.toString());
        selectedFile = null;
        filesStat.setText(Integer.toString(value.scannedFiles().size()));
        findingsStat.setText(Integer.toString(value.findings().size()));
        issueLink.setText("검사 알림 " + value.issues().size());
        summaryPanel.setVisible(true);
        resultsToolbar.setVisible(true);
        rebuildTree();
        StringBuilder messages = new StringBuilder();
        messages.append(value.cancelled() ? "검사가 중지되었습니다. 아래 결과는 일부 파일에 대한 결과입니다.\n\n"
                : value.issues().isEmpty() ? "검사가 완료되었습니다.\n\n" : "분석하지 못한 파일 또는 구문이 있습니다. 아래 알림을 확인하세요.\n\n");
        messages.append("검사 파일: ").append(value.scannedFiles().size()).append("개\n제외/건너뛴 항목: ").append(value.skippedFiles()).append("개\n\n");
        if (value.issues().isEmpty()) messages.append("검사 중 보고된 메시지가 없습니다.\n");
        for (ScanIssue issue : value.issues()) messages.append("• ").append(issue.file() == null ? "검사" : relative(issue.file())).append("\n  ").append(issue.message()).append("\n\n");
        messages.append("\n이 도구는 지원하는 SQL 위험 패턴을 찾는 MVP입니다. 결과가 0건이어도 안전을 보장하지 않습니다. 메서드·파일 사이의 데이터 흐름, 런타임 생성 SQL, 외부 라이브러리 래퍼 등은 검토 범위가 제한됩니다.");
        issuesArea.setText(messages.toString());
        issuesArea.setCaretPosition(0);
        applyFilters();
        statusLabel.setText((value.cancelled() ? "중지됨 · 부분 결과" : value.issues().isEmpty() ? "검사 완료" : "분석 알림 있음 · 검사 범위를 확인하세요")
                + "  ·  " + String.format(java.util.Locale.ROOT, "%.2f초", value.durationMillis() / 1000.0));
    }

    private void rebuildTree() {
        rebuildingTree = true;
        DefaultMutableTreeNode rootNode = new DefaultMutableTreeNode(new FileNode("모든 파일  ·  " + report.scannedFiles().size(), null));
        Map<Path, DefaultMutableTreeNode> nodes = new HashMap<>();
        Map<Path, Long> counts = report.findings().stream().collect(java.util.stream.Collectors.groupingBy(Finding::file, java.util.stream.Collectors.counting()));
        Path base = Files.isDirectory(report.root()) ? report.root() : report.root().getParent();
        nodes.put(base, rootNode);
        for (Path file : report.scannedFiles().stream().sorted().toList()) {
            Path rel;
            try { rel = base.relativize(file); } catch (IllegalArgumentException ex) { rel = file.getFileName(); }
            DefaultMutableTreeNode parent = rootNode;
            Path accumulated = base;
            for (Path segment : rel) {
                accumulated = accumulated.resolve(segment);
                DefaultMutableTreeNode child = nodes.get(accumulated);
                if (child == null) {
                    long count = counts.getOrDefault(file, 0L);
                    String suffix = accumulated.equals(file) && count > 0 ? "  (" + count + ")" : "";
                    child = new DefaultMutableTreeNode(new FileNode(segment.toString() + suffix, accumulated));
                    parent.add(child);
                    nodes.put(accumulated, child);
                }
                parent = child;
            }
        }
        fileTree.setModel(new DefaultTreeModel(rootNode));
        fileTree.expandRow(0);
        if (report.scannedFiles().size() <= 30)
            for (int row = 0; row < fileTree.getRowCount() && row < 80; row++) fileTree.expandRow(row);
        fileTree.setSelectionPath(new TreePath(rootNode.getPath()));
        rebuildingTree = false;
    }

    private void applyFilters() {
        if (report == null) return;
        Finding previous = selectedFinding;
        String query = searchField.getText().strip().toLowerCase(java.util.Locale.ROOT);
        List<Finding> filtered = report.findings().stream()
                .filter(f -> selectedFile == null || f.file().equals(selectedFile) || f.file().startsWith(selectedFile))
                .filter(f -> query.isEmpty() || (f.title() + " " + f.ruleId() + " " + f.reason() + " " + f.file()).toLowerCase(java.util.Locale.ROOT).contains(query))
                .sorted(Comparator.comparing(Finding::severity).thenComparing(f -> f.file().toString()).thenComparingInt(Finding::line)).toList();
        findingsModel.rows = filtered;
        findingsModel.fireTableDataChanged();
        findingsLabel.setText("검토할 항목  " + filtered.size() + " / " + report.findings().size());
        if (filtered.isEmpty()) {
            if (!report.findings().isEmpty()) {
                emptyTitle.setText("현재 필터에 맞는 결과가 없습니다");
                emptyText.setText("검색어 또는 왼쪽 파일 선택을 변경해 보세요.");
            } else {
                emptyTitle.setText(report.cancelled() ? "검사가 중지되었습니다" : !report.issues().isEmpty() ? "분석하지 못한 항목이 있습니다" : "검사한 범위에서 위험 후보가 없습니다");
                emptyText.setText(report.cancelled() ? "일부 파일만 검사했습니다. 재검사로 전체 결과를 확인하세요." : !report.issues().isEmpty()
                        ? "위의 검사 알림에서 누락된 파일과 원인을 확인하세요." : "지원하는 패턴에 대한 결과입니다. 전체 안전성을 보장하지는 않습니다.");
            }
            resultsCards.show(resultsBody, "empty");
            clearDetails();
        } else {
            resultsCards.show(resultsBody, "table");
            int index = Math.max(0, filtered.indexOf(previous));
            findingsTable.setRowSelectionInterval(index, index);
        }
    }

    private void showFinding(Finding finding) {
        setDetailsVisible(true);
        selectedFinding = finding;
        detailTitle.setText(finding.title());
        detailTitle.setToolTipText(finding.title());
        detailLocation.setText(relative(finding.file()) + ":" + finding.line() + "  ·  " + finding.ruleId() + "  ·  탐지 신뢰도 " + finding.confidence().label());
        detailLocation.setToolTipText(finding.file() + ":" + finding.line());
        original.setCode(finding.originalCode(), finding.originalStartLine());
        original.highlight(finding.line() - finding.originalStartLine(), finding.endLine() - finding.originalStartLine());
        suggested.setCode(finding.suggestedCode(), 1);
        StringBuilder text = new StringBuilder("의심 이유\n").append(finding.reason()).append("\n\n개선 방법\n").append(finding.recommendation()).append("\n\n추적 근거\n");
        for (String step : finding.trace()) text.append("• ").append(step).append('\n');
        text.append("\n탐지 신뢰도는 코드 패턴에 대한 판단입니다. 실제 외부 입력의 도달 가능성이나 취약점의 악용 가능성을 증명하지 않습니다.");
        explanation.setText(text.toString());
        explanation.setCaretPosition(0);
        copyButton.setEnabled(true);
        openButton.setEnabled(true);
        focusButton.setEnabled(true);
        loadSourceContext(finding);
    }

    private void loadSourceContext(Finding finding) {
        source.setCode("소스를 읽는 중…", 1);
        new SwingWorker<String[], Void>() {
            protected String[] doInBackground() throws Exception { return Files.readString(finding.file(), StandardCharsets.UTF_8).split("\\R", -1); }
            protected void done() {
                if (selectedFinding != finding) return;
                try {
                    String[] lines = get();
                    int from = Math.max(0, finding.line() - 10);
                    int to = Math.min(lines.length, Math.max(finding.endLine(), finding.line()) + 12);
                    source.setCode(String.join("\n", java.util.Arrays.copyOfRange(lines, Math.min(from, lines.length), Math.max(Math.min(from, lines.length), to))), from + 1);
                    source.highlight(finding.line() - 1 - from, finding.endLine() - 1 - from);
                } catch (Exception ex) { source.setCode("소스를 읽지 못했습니다. " + safeMessage(ex) + "\n파일 변경 후에는 다시 검사하세요.", 1); }
            }
        }.execute();
    }

    private void clearDetails() {
        selectedFinding = null;
        detailTitle.setText("항목을 선택하면 코드와 수정 예시를 비교합니다.");
        detailLocation.setText("탐지 결과는 검토 시작점입니다. 실제 입력 경로를 함께 확인하세요.");
        original.setCode("// 현재 코드가 여기에 표시됩니다.", 1);
        suggested.setCode("// 매개변수 바인딩 또는 허용 값 매핑 예시", 1);
        source.setCode("// 검토 항목을 선택하세요.", 1);
        explanation.setText("결과 목록에서 항목을 선택하면 의심 이유, 개선 방법과 추적 근거를 확인할 수 있습니다.");
        copyButton.setEnabled(false);
        openButton.setEnabled(false);
        focusButton.setEnabled(false);
        setDetailsVisible(false);
    }

    private void setDetailsVisible(boolean visible) {
        if (verticalSplit == null || comparisonFocused) return;
        boolean alreadyVisible = verticalSplit.getBottomComponent() != null;
        if (visible == alreadyVisible) return;
        verticalSplit.setBottomComponent(visible ? detailsPanel : null);
        verticalSplit.setDividerSize(visible ? 7 : 0);
        if (visible) verticalSplit.setDividerLocation(savedDividerLocation);
        revalidate();
        repaint();
    }

    private void setBusy(boolean busy) {
        directoryButton.setEnabled(!busy);
        fileButton.setEnabled(!busy);
        demoButton.setEnabled(!busy);
        scanButton.setEnabled(!busy && target != null);
        cancelButton.setVisible(busy);
        cancelButton.setEnabled(busy);
        exportButton.setEnabled(!busy && report != null);
        searchField.setEnabled(!busy);
        fileTree.setEnabled(!busy);
        findingsTable.setEnabled(!busy);
        issueLink.setEnabled(!busy && report != null);
        progress.setIndeterminate(busy);
        progress.setVisible(busy);
    }

    private void toggleComparisonFocus() {
        comparisonFocused = !comparisonFocused;
        if (comparisonFocused) savedDividerLocation = verticalSplit.getDividerLocation();
        sidebarPanel.setVisible(!comparisonFocused);
        topPanel.setVisible(!comparisonFocused);
        verticalSplit.setTopComponent(comparisonFocused ? null : resultsPanel);
        verticalSplit.setDividerSize(comparisonFocused ? 0 : 9);
        focusButton.setText(comparisonFocused ? "목록으로 돌아가기" : "비교 확대");
        focusButton.setToolTipText(comparisonFocused ? "요약과 결과 목록을 다시 표시합니다. Esc 키도 사용할 수 있습니다." : "상단 요약과 결과 목록을 접어 비교 영역을 확대합니다. Esc로 돌아갑니다.");
        if (comparisonFocused) detailTabs.setSelectedIndex(0);
        revalidate();
        repaint();
        SwingUtilities.invokeLater(() -> verticalSplit.setDividerLocation(comparisonFocused ? 0 : savedDividerLocation));
    }

    private void openSelectedFile() {
        if (selectedFinding == null) return;
        try {
            if (!Desktop.isDesktopSupported()) throw new IOException("기본 편집기 연동을 지원하지 않는 환경입니다.");
            Desktop desktop = Desktop.getDesktop();
            if (desktop.isSupported(Desktop.Action.EDIT)) desktop.edit(selectedFinding.file().toFile());
            else if (desktop.isSupported(Desktop.Action.OPEN)) desktop.open(selectedFinding.file().toFile());
            else throw new IOException("기본 파일 열기를 지원하지 않습니다.");
        } catch (Exception ex) { showError("원본 파일을 열지 못했습니다.\n" + selectedFinding.file(), ex); }
    }

    private void exportReport() {
        if (report == null) return;
        String[] options = {"HTML · 변경 비교 보고서", "JSON · 분석 결과", "취소"};
        int format = JOptionPane.showOptionDialog(this, "현재 전체 검사 결과를 어떤 형식으로 저장할까요?\n화면의 검색 필터는 내보내기에 적용되지 않습니다.", "보고서 내보내기", JOptionPane.DEFAULT_OPTION, JOptionPane.QUESTION_MESSAGE, null, options, options[0]);
        if (format < 0 || format > 1) return;
        String extension = format == 0 ? ".html" : ".json";
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("검사 보고서 저장");
        chooser.setSelectedFile(new java.io.File("injacking-report" + extension));
        if (chooser.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        Path output = chooser.getSelectedFile().toPath().toAbsolutePath();
        if (!output.toString().toLowerCase(java.util.Locale.ROOT).endsWith(extension)) output = output.resolveSibling(output.getFileName() + extension);
        if (Files.exists(output) && JOptionPane.showConfirmDialog(this, "이미 존재하는 파일입니다. 덮어쓸까요?\n" + output, "덮어쓰기 확인", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return;
        Path finalOutput = output;
        ScanReport snapshot = report;
        exportButton.setEnabled(false);
        new SwingWorker<Void, Void>() {
            protected Void doInBackground() throws Exception {
                if (format == 0) ReportExporter.writeHtml(snapshot, finalOutput);
                else ReportExporter.writeJson(snapshot, finalOutput);
                return null;
            }
            protected void done() {
                exportButton.setEnabled(report != null && (worker == null || worker.isDone()));
                try { get(); statusLabel.setText("보고서를 저장했습니다 · " + finalOutput); }
                catch (Exception ex) { showError("보고서를 저장하지 못했습니다.", ex); }
            }
        }.execute();
    }

    private String relative(Path path) {
        if (report == null) return path.toString();
        Path base = Files.isDirectory(report.root()) ? report.root() : report.root().getParent();
        try { return base.relativize(path).toString(); } catch (IllegalArgumentException ex) { return path.toString(); }
    }

    private void showError(String title, Throwable error) {
        JOptionPane.showMessageDialog(this, title + "\n\n" + safeMessage(error), "INJACKING", JOptionPane.ERROR_MESSAGE);
    }

    private static String safeMessage(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
        return cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
    }

    private record FileNode(String label, Path path) {
        public String toString() { return label; }
    }

    private final class FindingsModel extends AbstractTableModel {
        private List<Finding> rows = List.of();
        private final String[] columns = {"심각도", "검토 항목", "위치"};
        public int getRowCount() { return rows.size(); }
        public int getColumnCount() { return columns.length; }
        public String getColumnName(int column) { return columns[column]; }
        public Object getValueAt(int row, int column) {
            Finding finding = rows.get(row);
            return switch (column) {
                case 0 -> finding.severity().label();
                case 1 -> finding.title();
                default -> relative(finding.file()) + ":" + finding.line();
            };
        }
    }

    private final class FindingCellRenderer extends DefaultTableCellRenderer {
        private final Icon highDot = new SeverityDot(Theme.HIGH_INK);
        private final Icon mediumDot = new SeverityDot(Theme.WARNING_INK);
        private final Border cellPadding = new EmptyBorder(7, 14, 7, 10);
        private final Border selectionMarker = BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 3, 0, 0, Theme.REVIEW_ACCENT), new EmptyBorder(7, 11, 7, 10));

        public Component getTableCellRendererComponent(JTable table, Object value, boolean selected, boolean focus, int row, int column) {
            super.getTableCellRendererComponent(table, value, selected, false, row, column);
            setBorder(selected && column == 0 ? selectionMarker : cellPadding);
            setFont(Theme.font(column == 0 || (selected && column == 1) ? Font.BOLD : Font.PLAIN, 12));
            if (column == 0) {
                boolean high = findingsModel.rows.get(table.convertRowIndexToModel(row)).severity() == Severity.HIGH;
                setForeground(high ? Theme.HIGH_INK : Theme.WARNING_INK);
                setIcon(high ? highDot : mediumDot);
                setIconTextGap(7);
            } else {
                setForeground(selected ? table.getSelectionForeground() : column == 1 ? Theme.INK : Theme.MUTED);
                setIcon(null);
            }
            putClientProperty("html.disable", Boolean.TRUE);
            setToolTipText(String.valueOf(value));
            return this;
        }
    }

    private record SeverityDot(Color color) implements Icon {
        @Override public int getIconWidth() { return 7; }
        @Override public int getIconHeight() { return 7; }
        @Override public void paintIcon(Component c, Graphics g, int x, int y) {
            Graphics2D dot = (Graphics2D) g.create();
            dot.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            dot.setColor(color);
            dot.fillOval(x, y, getIconWidth(), getIconHeight());
            dot.dispose();
        }
    }
}
