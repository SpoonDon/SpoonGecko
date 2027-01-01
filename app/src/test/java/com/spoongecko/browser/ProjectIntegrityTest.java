package com.spoongecko.browser;

import org.junit.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import java.io.File;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.xml.parsers.DocumentBuilderFactory;

import static org.junit.Assert.assertTrue;

/**
 * Lightweight structural guard tests to catch duplicate manifest entries,
 * duplicate layout view IDs, and silent regrowth of modularized files.
 */
public class ProjectIntegrityTest {

    private static final String ANDROID_NS = "http://schemas.android.com/apk/res/android";

    private static File appDir() {
        final File local = new File("src/main/AndroidManifest.xml");
        if (local.exists()) return new File(".");
        final File fromRoot = new File("app/src/main/AndroidManifest.xml");
        if (fromRoot.exists()) return new File("app");
        throw new IllegalStateException("Cannot locate app/src/main from cwd="
                + new File(".").getAbsolutePath());
    }

    private static Document parseXml(File file) throws Exception {
        final DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        dbf.setNamespaceAware(true);
        dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        return dbf.newDocumentBuilder().parse(file);
    }

    @Test
    public void androidManifest_hasNoDuplicatePermissionsOrComponents() throws Exception {
        final File manifest = new File(appDir(), "src/main/AndroidManifest.xml");
        final Document doc = parseXml(manifest);

        final String[] tags = {"uses-permission", "activity", "service", "receiver", "provider"};
        final StringBuilder errors = new StringBuilder();

        for (String tag : tags) {
            final NodeList nodes = doc.getElementsByTagName(tag);
            final Set<String> seen = new HashSet<>();
            for (int i = 0; i < nodes.getLength(); i++) {
                final Element el = (Element) nodes.item(i);
                final String name = el.getAttributeNS(ANDROID_NS, "name");
                if (name == null || name.isEmpty()) continue;
                if (!seen.add(name)) {
                    errors.append("Duplicate <").append(tag).append("> android:name=\"")
                            .append(name).append("\"\n");
                }
            }
        }
        assertTrue(errors.toString(), errors.length() == 0);
    }

    @Test
    public void layoutXmlFiles_haveNoDuplicateViewIds() throws Exception {
        final File layoutDir = new File(appDir(), "src/main/res/layout");
        final File[] xmlFiles = layoutDir.listFiles((dir, name) -> name.endsWith(".xml"));
        assertTrue("No layout XML files found in " + layoutDir.getAbsolutePath(),
                xmlFiles != null && xmlFiles.length > 0);

        final StringBuilder errors = new StringBuilder();
        for (File xml : xmlFiles) {
            final Document doc = parseXml(xml);
            final Map<String, Integer> counts = new HashMap<>();
            final NodeList all = doc.getElementsByTagName("*");
            for (int i = 0; i < all.getLength(); i++) {
                final Element el = (Element) all.item(i);
                final String rawId = el.getAttributeNS(ANDROID_NS, "id");
                if (rawId == null || rawId.isEmpty()) continue;
                final int slash = rawId.indexOf('/');
                final String id = slash >= 0 ? rawId.substring(slash + 1) : rawId;
                counts.put(id, counts.getOrDefault(id, 0) + 1);
            }
            for (Map.Entry<String, Integer> entry : counts.entrySet()) {
                if (entry.getValue() > 1) {
                    errors.append(xml.getName()).append(": duplicate @id/")
                            .append(entry.getKey()).append(" (").append(entry.getValue())
                            .append(" occurrences)\n");
                }
            }
        }
        assertTrue(errors.toString(), errors.length() == 0);
    }

    @Test
    public void modularizedFiles_stayWithinLineBudgets() throws Exception {
        final File srcDir = new File(appDir(), "src/main/java/com/spoongecko/browser");
        final Map<String, Integer> budgets = new HashMap<>();
        budgets.put("SettingsActivity.java", 850);
        budgets.put("SettingsPickers.java", 750);
        budgets.put("ClearBrowsingDataDialog.java", 900);
        budgets.put("ExtensionManager.java", 1850);
        budgets.put("ExtensionToolbar.java", 720);
        budgets.put("ExtensionSubscriptions.java", 580);
        budgets.put("ExtensionBackup.java", 260);
        budgets.put("TabSwitcher.java", 1120);
        budgets.put("TabSwitcherDrag.java", 1150);
        budgets.put("TabSwitcherGrid.java", 760);
        budgets.put("TabSwitcherMenus.java", 420);
        budgets.put("FilePicker.java", 1360);
        budgets.put("FilePickerDialogs.java", 710);
        budgets.put("FilePickerStorage.java", 920);
        budgets.put("FilePickerIntents.java", 200);
        budgets.put("AppUpdateManager.java", 1280);
        budgets.put("AppUpdateDialogs.java", 580);
        budgets.put("AppUpdateApkUtils.java", 340);
        budgets.put("AppUpdateNotifications.java", 200);
        budgets.put("DownloadEngine.java", 1320);
        budgets.put("DownloadNotifications.java", 250);
        budgets.put("DownloadSinks.java", 210);
        budgets.put("DownloadFileActions.java", 270);
        budgets.put("MainActivity.java", 5320);
        budgets.put("MainActivitySiteInfo.java", 310);
        budgets.put("MainActivityHomeShortcuts.java", 310);
        budgets.put("MainActivityToolbarLayout.java", 380);
        budgets.put("MainActivitySelection.java", 460);

        final StringBuilder errors = new StringBuilder();
        for (Map.Entry<String, Integer> entry : budgets.entrySet()) {
            final File f = new File(srcDir, entry.getKey());
            assertTrue("Missing " + f.getName(), f.exists());
            final List<String> lines = Files.readAllLines(f.toPath());
            if (lines.size() > entry.getValue()) {
                errors.append(entry.getKey()).append(" has ").append(lines.size())
                        .append(" lines (budget: ").append(entry.getValue()).append(")\n");
            }
        }
        assertTrue(errors.toString(), errors.length() == 0);
    }
}
