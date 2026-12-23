package dev.eno2.openrgbremote

import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.assertTrue

/**
 * Guards that the SSH secret store (KeystoreSecretStore, SharedPreferences file "ssh_secrets")
 * never ends up in cloud backup or device transfer.
 */
class BackupRulesTest {
    private val secretsFile = "ssh_secrets.xml"

    private fun rules(name: String): Element =
        DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/res/xml/$name")).documentElement

    private fun Element.rules(tag: String): List<Pair<String, String>> =
        (0 until getElementsByTagName(tag).length).map {
            val e = getElementsByTagName(tag).item(it) as Element
            e.getAttribute("domain") to e.getAttribute("path")
        }

    private fun assertSecretsExcluded(scope: Element, label: String) {
        val includes = scope.rules("include")
        // Without any <include>, Android backs up everything, including shared_prefs.
        val covered = includes.isEmpty() ||
            includes.any { (domain, _) -> domain == "sharedpref" || domain == "root" }
        assertTrue(
            !covered || "sharedpref" to secretsFile in scope.rules("exclude"),
            "$label covers the secret store: add an <exclude> for sharedpref/$secretsFile",
        )
    }

    @Test
    fun `backup_rules excludes the SSH secret store`() {
        assertSecretsExcluded(rules("backup_rules.xml"), "backup_rules.xml")
    }

    @Test
    fun `data_extraction_rules excludes the SSH secret store for backup and transfer`() {
        val root = rules("data_extraction_rules.xml")
        for (section in listOf("cloud-backup", "device-transfer")) {
            val nodes = root.getElementsByTagName(section)
            assertTrue(nodes.length == 1, "data_extraction_rules.xml needs one <$section>")
            assertSecretsExcluded(nodes.item(0) as Element, "<$section>")
        }
    }
}
