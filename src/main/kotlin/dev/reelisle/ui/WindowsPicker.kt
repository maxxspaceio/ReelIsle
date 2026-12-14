package dev.reelisle.ui

import java.io.File
import java.util.Base64

/**
 * Modern Windows file/folder picker (IFileOpenDialog / IFileSaveDialog
 * with FOS_PICKFOLDERS for folders), replacing the dated JFileChooser
 * look on Windows.
 *
 * Route chosen over JNA: no new dependency and no installer growth.
 * A short PowerShell script (in-box powershell.exe, -WindowStyle
 * Hidden so no console window flashes) compiles a small COM interop
 * shim with Add-Type and shows the real Vista-style dialog owned by
 * a topmost dummy form, so it cannot open behind the app window.
 * The picked path comes back on stdout as UTF-8; exit code 2 means
 * the user cancelled (no fallback dialog), anything else is a
 * failure and the caller falls back to JFileChooser. Non-Windows
 * platforms never reach this code.
 *
 * Title / extension / suggested name travel Base64-encoded inside
 * the script, so Chinese, spaces and quotes cannot break quoting.
 */

internal enum class PickerMode { Folder, OpenFile, SaveFile }

internal sealed interface PickerResult {
    data class Selected(val file: File) : PickerResult
    data object Cancelled : PickerResult
    data class Failed(val reason: String) : PickerResult
}

internal fun isWindows(): Boolean =
    System.getProperty("os.name")?.lowercase()?.contains("win") == true

/** Blocking; call from a background thread, never composition. */
internal fun runWindowsPicker(
    mode: PickerMode,
    title: String,
    ext: String? = null,
    suggested: String? = null,
): PickerResult {
    val script = windowsPickerScript(mode, title, ext, suggested)
    val process = try {
        ProcessBuilder(
            "powershell.exe",
            "-NoProfile", "-NonInteractive", "-STA",
            "-WindowStyle", "Hidden",
            "-EncodedCommand", encodePowerShellCommand(script),
        ).start()
    } catch (e: Exception) {
        return PickerResult.Failed("powershell 启动失败：${e.message}")
    }
    // Drain both streams concurrently so a full pipe cannot deadlock
    // the dialog; there is no timeout because the user may browse
    // for as long as they like.
    var stdout = ""
    var stderr = ""
    val outThread = Thread {
        stdout = process.inputStream.readBytes().toString(Charsets.UTF_8)
    }.apply { isDaemon = true; start() }
    val errThread = Thread {
        stderr = process.errorStream.readBytes().toString(Charsets.UTF_8)
    }.apply { isDaemon = true; start() }
    val exit = try {
        process.waitFor()
    } catch (e: InterruptedException) {
        process.destroyForcibly()
        Thread.currentThread().interrupt()
        return PickerResult.Failed("选择被中断")
    }
    outThread.join(2_000)
    errThread.join(2_000)
    return pickerOutcome(exit, stdout, stderr)
}

/** Pure exit-code/stdout mapping, unit-tested (incl. Chinese paths). */
internal fun pickerOutcome(exitCode: Int, stdout: String, stderr: String): PickerResult =
    when {
        exitCode == 2 -> PickerResult.Cancelled
        exitCode == 0 && stdout.isNotBlank() -> PickerResult.Selected(File(stdout.trim()))
        else -> PickerResult.Failed(
            "现代选择器失败（exit=$exitCode）" +
                stderr.trim().takeIf { it.isNotEmpty() }?.let { "：$it" }.orEmpty()
        )
    }

internal fun encodePowerShellCommand(script: String): String =
    Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE))

private fun b64(text: String): String =
    Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

internal fun windowsPickerScript(
    mode: PickerMode,
    title: String,
    ext: String? = null,
    suggested: String? = null,
): String {
    val modeName = when (mode) {
        PickerMode.Folder -> "folder"
        PickerMode.OpenFile -> "open"
        PickerMode.SaveFile -> "save"
    }
    return """
${'$'}ErrorActionPreference = 'Stop'
try {
    [Console]::OutputEncoding = [Text.Encoding]::UTF8
    ${'$'}title = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String('${b64(title)}'))
    ${'$'}ext = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String('${b64(ext.orEmpty())}'))
    ${'$'}suggested = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String('${b64(suggested.orEmpty())}'))
    Add-Type -ReferencedAssemblies System.Windows.Forms,System.Drawing -TypeDefinition @'
$CSHARP_SHIM
'@
    ${'$'}result = [ReelIslePicker]::Pick('$modeName', ${'$'}title, ${'$'}ext, ${'$'}suggested)
    if (${'$'}null -eq ${'$'}result) { exit 2 }
    [Console]::Out.Write(${'$'}result)
    exit 0
} catch {
    [Console]::Error.Write(${'$'}_.Exception.Message)
    exit 1
}
""".trimIndent()
}

// COM interop for IFileDialog. Vtable order follows shobjidl_core.h;
// HRESULTs are returned raw (PreserveSig) so ERROR_CANCELLED
// (0x800704C7) can be told apart from real failures.
private const val CSHARP_SHIM = """
using System;
using System.Runtime.InteropServices;
using System.Windows.Forms;

[StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
public struct ComDlgFilterSpec {
    [MarshalAs(UnmanagedType.LPWStr)] public string Name;
    [MarshalAs(UnmanagedType.LPWStr)] public string Spec;
}

[ComImport, Guid("B4DB1657-70D7-485E-8E3E-6FCB5A5C1802"),
 InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
public interface IModalWindow {
    [PreserveSig] int Show(IntPtr hwndOwner);
}

[ComImport, Guid("43826D1E-E718-42EE-BC55-A1E261C37BFE"),
 InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
public interface IShellItem {
    [PreserveSig] int BindToHandler(IntPtr pbc, ref Guid bhid, ref Guid riid, out IntPtr ppv);
    [PreserveSig] int GetParent(out IShellItem ppsi);
    [PreserveSig] int GetDisplayName(uint sigdnName, out IntPtr ppszName);
    [PreserveSig] int GetAttributes(uint sfgaoMask, out uint psfgaoAttribs);
    [PreserveSig] int Compare(IShellItem psi, uint hint, out int piOrder);
}

[ComImport, Guid("42F85136-DB7E-439C-85F1-E4075D135FC8"),
 InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
public interface IFileDialog : IModalWindow {
    [PreserveSig] int SetFileTypes(uint cFileTypes,
        [MarshalAs(UnmanagedType.LPArray)] ComDlgFilterSpec[] rgFilterSpec);
    [PreserveSig] int SetFileTypeIndex(uint iFileType);
    [PreserveSig] int GetFileTypeIndex(out uint piFileType);
    [PreserveSig] int Advise(IntPtr pfde, out uint pdwCookie);
    [PreserveSig] int Unadvise(uint dwCookie);
    [PreserveSig] int SetOptions(uint fos);
    [PreserveSig] int GetOptions(out uint pfos);
    [PreserveSig] int SetDefaultFolder(IShellItem psi);
    [PreserveSig] int SetFolder(IShellItem psi);
    [PreserveSig] int GetFolder(out IShellItem ppsi);
    [PreserveSig] int GetCurrentSelection(out IShellItem ppsi);
    [PreserveSig] int SetFileName([MarshalAs(UnmanagedType.LPWStr)] string pszName);
    [PreserveSig] int GetFileName(out IntPtr ppszName);
    [PreserveSig] int SetTitle([MarshalAs(UnmanagedType.LPWStr)] string pszTitle);
    [PreserveSig] int SetOkButtonLabel([MarshalAs(UnmanagedType.LPWStr)] string pszText);
    [PreserveSig] int SetFileNameLabel([MarshalAs(UnmanagedType.LPWStr)] string pszLabel);
    [PreserveSig] int GetResult(out IShellItem ppsi);
    [PreserveSig] int AddPlace(IShellItem psi, int fdap);
    [PreserveSig] int SetDefaultExtension([MarshalAs(UnmanagedType.LPWStr)] string pszDefaultExtension);
    [PreserveSig] int Close(int hr);
    [PreserveSig] int SetClientGuid(ref Guid guid);
    [PreserveSig] int ClearClientData();
    [PreserveSig] int SetFilter(IntPtr pFilter);
}

[ComImport, Guid("DC1C5A9C-E88A-4DDE-A5A1-60F82A20AEF7")]
public class FileOpenDialogClass { }

[ComImport, Guid("C0B4E2F3-BA21-4773-8DBA-335EC946EB8B")]
public class FileSaveDialogClass { }

public static class ReelIslePicker {
    private const uint FOS_OVERWRITEPROMPT = 0x00000002;
    private const uint FOS_PICKFOLDERS = 0x00000020;
    private const uint FOS_FORCEFILESYSTEM = 0x00000040;
    private const uint FOS_PATHMUSTEXIST = 0x00000800;
    private const uint FOS_FILEMUSTEXIST = 0x00001000;
    private const uint SIGDN_FILESYSPATH = 0x80058000;
    private const int ERROR_CANCELLED = unchecked((int)0x800704C7);

    private static void Check(int hr, string what) {
        if (hr < 0) throw new COMException(what + " failed", hr);
    }

    // Returns the picked filesystem path, or null when cancelled.
    public static string Pick(string mode, string title, string ext, string suggested) {
        IFileDialog dialog = mode == "save"
            ? (IFileDialog)new FileSaveDialogClass()
            : (IFileDialog)new FileOpenDialogClass();
        // Topmost dummy owner so the dialog cannot open behind the app.
        Form owner = new Form {
            ShowInTaskbar = false,
            FormBorderStyle = FormBorderStyle.None,
            Width = 1, Height = 1,
            StartPosition = FormStartPosition.Manual,
            Location = new System.Drawing.Point(-32000, -32000),
            TopMost = true,
            Opacity = 0
        };
        try {
            uint options;
            Check(dialog.GetOptions(out options), "GetOptions");
            options |= FOS_FORCEFILESYSTEM | FOS_PATHMUSTEXIST;
            if (mode == "folder") options |= FOS_PICKFOLDERS;
            if (mode == "open") options |= FOS_FILEMUSTEXIST;
            if (mode == "save") options |= FOS_OVERWRITEPROMPT;
            Check(dialog.SetOptions(options), "SetOptions");
            if (!string.IsNullOrEmpty(title)) dialog.SetTitle(title);
            if (mode != "folder" && !string.IsNullOrEmpty(ext)) {
                ComDlgFilterSpec[] filters = new ComDlgFilterSpec[] {
                    new ComDlgFilterSpec {
                        Name = ext.ToUpperInvariant() + " 文件",
                        Spec = "*." + ext
                    },
                    new ComDlgFilterSpec { Name = "所有文件", Spec = "*.*" }
                };
                Check(dialog.SetFileTypes((uint)filters.Length, filters), "SetFileTypes");
                dialog.SetFileTypeIndex(1);
            }
            if (mode == "save") {
                if (!string.IsNullOrEmpty(suggested)) dialog.SetFileName(suggested);
                if (!string.IsNullOrEmpty(ext)) dialog.SetDefaultExtension(ext);
            }
            owner.Show();
            int hr = dialog.Show(owner.Handle);
            if (hr == ERROR_CANCELLED) return null;
            Check(hr, "Show");
            IShellItem item;
            Check(dialog.GetResult(out item), "GetResult");
            try {
                IntPtr namePtr;
                Check(item.GetDisplayName(SIGDN_FILESYSPATH, out namePtr), "GetDisplayName");
                try { return Marshal.PtrToStringUni(namePtr); }
                finally { Marshal.FreeCoTaskMem(namePtr); }
            } finally {
                Marshal.ReleaseComObject(item);
            }
        } finally {
            owner.Close();
            owner.Dispose();
            Marshal.ReleaseComObject(dialog);
        }
    }
}
"""
