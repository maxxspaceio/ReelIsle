; ReelIsle Windows EXE installer (Inno Setup 6).
;
; Why Inno instead of the jpackage/WiX EXE: WiX/MSI installers key on
; ProductCode + UpgradeCode + version, so reinstalling the same version
; (or a downgrade) is blocked / goes to maintenance mode. Inno Setup,
; like NSIS, simply overwrites files in the install directory under a
; fixed AppId, so the same version, a newer version, or an older version
; can all be installed directly over an existing copy, leaving a single
; uninstall entry. That is the behaviour users expect from EXE installers.
;
; AppId below is permanent - never change it, or upgrades will install
; side by side with a second uninstall entry. It intentionally matches
; the MSI upgrade UUID in build.gradle.kts (same product identity).
;
; Build (CI does this; locally on Windows after createDistributable):
;   iscc /DAppVersion=0.1.68 packaging\reelisle.iss
; AppImageDir defaults to the Compose createDistributable output.

#ifndef AppVersion
  #define AppVersion "0.1.0"
#endif
#ifndef AppImageDir
  #define AppImageDir "..\build\compose\binaries\main\app\ReelIsle"
#endif
#ifndef OutputDir
  #define OutputDir "..\build\installer"
#endif

[Setup]
AppId={{4D3B52EB-DF90-4673-A50C-90D5E48385D2}
AppName=ReelIsle
AppVersion={#AppVersion}
AppPublisher=MaxxSpace
AppPublisherURL=https://github.com/maxxspaceio/Reellsle
AppSupportURL=https://github.com/maxxspaceio/Reellsle/issues
AppUpdatesURL=https://github.com/maxxspaceio/Reellsle/releases
AppCopyright=Copyright (C) 2026 MaxxSpace
AppComments=ReelIsle local image and video manager with LAN phone access. User data is stored in %USERPROFILE%\.reelisle and is not removed by uninstall.
DefaultDirName={localappdata}\Programs\ReelIsle
DefaultGroupName=ReelIsle
DisableProgramGroupPage=yes
PrivilegesRequired=lowest
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
OutputDir={#OutputDir}
OutputBaseFilename=ReelIsle-{#AppVersion}
SetupIconFile=reelisle.ico
UninstallDisplayIcon={app}\ReelIsle.exe
UninstallDisplayName=ReelIsle
; Complete version resource: an unsigned installer with sparse
; VersionInfo looks worse to download-reputation heuristics
; (Chrome Safe Browsing / SmartScreen) than one that fully
; identifies product, company, version and original file name.
; This does not replace code signing; see docs/windows-signing.md.
VersionInfoVersion={#AppVersion}.0
VersionInfoProductVersion={#AppVersion}.0
VersionInfoTextVersion={#AppVersion}
VersionInfoProductTextVersion={#AppVersion}
VersionInfoCompany=MaxxSpace
VersionInfoDescription=ReelIsle Setup - local image and video manager
VersionInfoProductName=ReelIsle
VersionInfoCopyright=Copyright (C) 2026 MaxxSpace
VersionInfoOriginalFileName=ReelIsle-{#AppVersion}.exe
Compression=lzma2/ultra64
SolidCompression=yes
WizardStyle=modern
CloseApplications=yes
CloseApplicationsFilter=ReelIsle.exe
RestartApplications=no
UsePreviousAppDir=yes
UsePreviousTasks=yes

[Tasks]
Name: "desktopicon"; Description: "Create a desktop shortcut"; GroupDescription: "Additional shortcuts:"

[Files]
; ignoreversion: always overwrite, including same-version reinstalls and
; downgrades. User data lives in %USERPROFILE%\.reelisle, outside {app},
; and is never touched by install/uninstall.
Source: "{#AppImageDir}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\ReelIsle"; Filename: "{app}\ReelIsle.exe"
Name: "{group}\Uninstall ReelIsle"; Filename: "{uninstallexe}"
Name: "{autodesktop}\ReelIsle"; Filename: "{app}\ReelIsle.exe"; Tasks: desktopicon

[Run]
Filename: "{app}\ReelIsle.exe"; Description: "Launch ReelIsle"; Flags: nowait postinstall skipifsilent unchecked

[Code]
// --- Old MSI migration -----------------------------------------------------
// Builds before the Inno EXE shipped as jpackage MSI/EXE (random upgrade
// UUID, version 0.1.0). Installing this EXE over such a copy would leave
// two installs and two uninstall entries, so detect MSI-registered
// ReelIsle entries (DisplayName + MsiExec uninstall string, which our own
// Inno entry never has) and uninstall the old MSI product first. Only the
// old program registration/files are removed; the library and settings in
// %USERPROFILE%\.reelisle are preserved. Interactive installs ask first;
// silent installs proceed automatically (standard migration behaviour).

function IsGuidString(S: String): Boolean;
begin
  Result := (Length(S) = 38) and (S[1] = '{') and (S[38] = '}');
end;

function ExtractGuid(S: String): String;
var
  P: Integer;
begin
  Result := '';
  P := Pos('{', S);
  if (P > 0) and (Length(S) >= P + 37) then
    Result := Copy(S, P, 38);
  if not IsGuidString(Result) then
    Result := '';
end;

procedure AddCode(var Codes: TArrayOfString; Code: String);
var
  I: Integer;
begin
  if Code = '' then
    Exit;
  for I := 0 to GetArrayLength(Codes) - 1 do
    if CompareText(Codes[I], Code) = 0 then
      Exit;
  SetArrayLength(Codes, GetArrayLength(Codes) + 1);
  Codes[GetArrayLength(Codes) - 1] := Code;
end;

procedure ScanUninstallRoot(Root: Integer; var Codes: TArrayOfString);
var
  I: Integer;
  Names: TArrayOfString;
  Key, DisplayName, UninstallString, Code: String;
begin
  if RegGetSubkeyNames(Root,
      'Software\Microsoft\Windows\CurrentVersion\Uninstall', Names) then
  begin
    for I := 0 to GetArrayLength(Names) - 1 do
    begin
      Key := 'Software\Microsoft\Windows\CurrentVersion\Uninstall\' + Names[I];
      if RegQueryStringValue(Root, Key, 'DisplayName', DisplayName) and
         (CompareText(DisplayName, 'ReelIsle') = 0) and
         RegQueryStringValue(Root, Key, 'UninstallString', UninstallString) and
         (Pos('msiexec', Lowercase(UninstallString)) > 0) then
      begin
        if IsGuidString(Names[I]) then
          Code := Names[I]
        else
          Code := ExtractGuid(UninstallString);
        AddCode(Codes, Code);
      end;
    end;
  end;
end;

function FindOldMsiProductCodes(var Codes: TArrayOfString): Integer;
begin
  SetArrayLength(Codes, 0);
  ScanUninstallRoot(HKCU64, Codes);
  ScanUninstallRoot(HKLM64, Codes);
  ScanUninstallRoot(HKCU32, Codes);
  ScanUninstallRoot(HKLM32, Codes);
  Result := GetArrayLength(Codes);
end;

// CloseApplications only sends a close request, which ReelIsle treats
// as minimise-to-tray: the process (and file locks) survive and the
// overwrite can fail. Detect a running copy and really close it.
function IsReelIsleRunning(): Boolean;
begin
  // Window-title lookup instead of shelling out to cmd/tasklist:
  // the main window (even hidden to tray) keeps its HWND and title,
  // and avoiding a hidden cmd.exe with output redirection removes a
  // pattern download-reputation heuristics dislike. taskkill below
  // only runs after the user confirms in the prompt.
  Result := FindWindowByWindowName('ReelIsle') <> 0;
end;

function CloseRunningReelIsle(): String;
var
  ResultCode: Integer;
begin
  Result := '';
  if not IsReelIsleRunning() then
    Exit;
  if not WizardSilent() then
  begin
    if MsgBox('ReelIsle 正在运行（可能在系统托盘中）。继续安装需要先关闭它，' +
              '素材库与设置不会受影响。是否关闭并继续？',
              mbConfirmation, MB_YESNO) = IDNO then
    begin
      Result := '已取消：请先退出 ReelIsle（托盘图标右键 → 退出），再运行本安装程序。';
      Exit;
    end;
  end;
  Exec('taskkill.exe', '/IM ReelIsle.exe /F', '', SW_HIDE,
    ewWaitUntilTerminated, ResultCode);
  Sleep(800);
  if IsReelIsleRunning() then
    Result := '无法关闭正在运行的 ReelIsle。请先退出它（托盘图标右键 → 退出），再运行本安装程序。';
end;

function PrepareToInstall(var NeedsRestart: Boolean): String;
var
  Codes: TArrayOfString;
  I, ResultCode: Integer;
begin
  Result := CloseRunningReelIsle();
  if Result <> '' then
    Exit;
  if FindOldMsiProductCodes(Codes) = 0 then
    Exit;
  if not WizardSilent() then
  begin
    if MsgBox('检测到旧版 ReelIsle（MSI 安装）。继续安装前需要先卸载旧版程序，' +
              '否则会出现两份安装。你的素材库与设置保存在用户目录 .reelisle 中，不会被删除。' + #13#10#13#10 + '是否卸载旧版并继续？',
              mbConfirmation, MB_YESNO) = IDNO then
    begin
      Result := '已取消：请先在「设置 → 应用」中卸载旧版 ReelIsle，再运行本安装程序。';
      Exit;
    end;
  end;
  for I := 0 to GetArrayLength(Codes) - 1 do
  begin
    if (not Exec('msiexec.exe', '/x ' + Codes[I] + ' /qn /norestart', '',
        SW_HIDE, ewWaitUntilTerminated, ResultCode)) or
       ((ResultCode <> 0) and (ResultCode <> 1605) and (ResultCode <> 3010)) then
    begin
      Result := '旧版 ReelIsle 卸载失败（msiexec 代码 ' + IntToStr(ResultCode) +
                '）。请先在「设置 → 应用」中手动卸载旧版，再运行本安装程序。';
      Exit;
    end;
  end;
end;
