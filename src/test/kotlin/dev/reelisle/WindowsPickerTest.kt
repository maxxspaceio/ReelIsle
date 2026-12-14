package dev.reelisle

import dev.reelisle.ui.PickerMode
import dev.reelisle.ui.PickerResult
import dev.reelisle.ui.encodePowerShellCommand
import dev.reelisle.ui.pickerOutcome
import dev.reelisle.ui.windowsPickerScript
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.util.Base64

/** Modern Windows picker plumbing (dialog itself needs a real Windows box). */
class WindowsPickerTest {

    @Test
    fun `folder script uses pick-folders dialog and base64 title`() {
        val script = windowsPickerScript(PickerMode.Folder, "选择要添加的文件夹")
        assertTrue(script.contains("FOS_PICKFOLDERS = 0x00000020"), script)
        assertTrue(script.contains("FileOpenDialogClass"))
        assertTrue(script.contains("[ReelIslePicker]::Pick('folder'"))
        // Title travels Base64-encoded: no raw quoting hazards.
        val encoded = Base64.getEncoder()
            .encodeToString("选择要添加的文件夹".toByteArray(Charsets.UTF_8))
        assertTrue(script.contains(encoded))
    }

    @Test
    fun `save script uses save dialog with suggested name`() {
        val script = windowsPickerScript(
            PickerMode.SaveFile, "导出元数据 JSON",
            ext = "json", suggested = "reelisle-metadata.json",
        )
        assertTrue(script.contains("FileSaveDialogClass"))
        assertTrue(script.contains("FOS_OVERWRITEPROMPT"))
        assertTrue(script.contains("[ReelIslePicker]::Pick('save'"))
    }

    @Test
    fun `encoded command round-trips as utf16le`() {
        val script = windowsPickerScript(PickerMode.OpenFile, "导入 \"元数据\" JSON", ext = "json")
        val decoded = String(
            Base64.getDecoder().decode(encodePowerShellCommand(script)),
            Charsets.UTF_16LE,
        )
        assertEquals(script, decoded)
    }

    @Test
    fun `outcome maps cancel selected chinese path and failure`() {
        assertEquals(PickerResult.Cancelled, pickerOutcome(2, "", ""))
        assertEquals(
            PickerResult.Selected(File("D:\\我的 照片\\2026 旅行")),
            pickerOutcome(0, "D:\\我的 照片\\2026 旅行", ""),
        )
        val failed = pickerOutcome(1, "", "Add-Type failed")
        assertTrue(failed is PickerResult.Failed && failed.reason.contains("Add-Type"))
        // Exit 0 with no path is a failure, never a phantom selection.
        assertTrue(pickerOutcome(0, "  ", "") is PickerResult.Failed)
    }
}
