; Setup program for Jarvis on Windows (Inno Setup 6). Build it with scripts/build_windows.py, which runs:
;   ISCC.exe /DAppVersion=0.1.0 /DAppVersionNumeric=0.1.0.0 /DSourceDir=<PyInstaller folder> /DOutputDir=<folder> jarvis.iss
;
; Installs for the current user only (no administrator rights needed) into %LOCALAPPDATA%\Programs\Jarvis,
; adds Start-menu shortcuts, and optionally puts jarvis.exe on PATH. Upgrades install over the previous version.

#ifndef AppVersion
  #error AppVersion is not set: build with scripts/build_windows.py
#endif
#ifndef AppVersionNumeric
  #define AppVersionNumeric AppVersion
#endif
#ifndef SourceDir
  #error SourceDir is not set: build with scripts/build_windows.py
#endif
#ifndef OutputDir
  #define OutputDir "..\..\dist"
#endif

#define AppName "Jarvis"
#define AppExe "jarvis.exe"

[Setup]
; Never change AppId: Windows uses it to recognise upgrades and the uninstaller.
AppId={{BB1259FE-F917-413E-BCD4-A46AADDFE6CF}
AppName={#AppName}
AppVersion={#AppVersion}
AppVerName={#AppName} {#AppVersion}
AppPublisher=Jarvis
AppPublisherURL=https://github.com/Omnimor/Jarvis
AppComments=Instant replay clipping: keeps the last seconds of your screen and saves them as a clip.
VersionInfoVersion={#AppVersionNumeric}
VersionInfoDescription={#AppName} setup
DefaultDirName={autopf}\{#AppName}
DisableProgramGroupPage=yes
PrivilegesRequired=lowest
#if VER >= EncodeVer(6, 3, 0)
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
#else
ArchitecturesAllowed=x64
ArchitecturesInstallIn64BitMode=x64
#endif
MinVersion=10.0
OutputDir={#OutputDir}
OutputBaseFilename=Jarvis-Setup-{#AppVersion}
Compression=lzma2/ultra64
SolidCompression=yes
WizardStyle=modern
UninstallDisplayName={#AppName}
UninstallDisplayIcon={app}\{#AppExe}
ChangesEnvironment=yes
CloseApplications=yes
RestartApplications=no
SetupLogging=yes

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Messages]
WelcomeLabel2=This installs [name/ver] for your Windows account (no administrator rights needed).%n%nJarvis keeps the last seconds of your screen in a rolling buffer and saves them as a clip when you press Alt+F8.
FinishedLabel=Start Jarvis from the Start menu. While it runs, Alt+F8 saves the last 30 seconds to Videos\Jarvis.%n%n"Jarvis self-test" checks FFmpeg, your GPU encoder and the hotkeys, and writes a report to Documents.

[Tasks]
Name: "addtopath"; Description: "Add Jarvis to PATH, so ""jarvis"" works in any terminal"; GroupDescription: "Command line:"
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"; Flags: unchecked

[InstallDelete]
; PyInstaller's support files change between versions; remove the old ones before installing the new.
Type: filesandordirs; Name: "{app}\_internal"

[Files]
Source: "{#SourceDir}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{autoprograms}\{#AppName}"; Filename: "{app}\{#AppExe}"; Parameters: "record"; WorkingDir: "{app}"; Comment: "Start the replay buffer. Alt+F8 saves the last 30 seconds."
Name: "{autoprograms}\{#AppName} self-test"; Filename: "{app}\{#AppExe}"; Parameters: "selftest --report ""{userdocs}\Jarvis selftest report.txt"""; WorkingDir: "{userdocs}"; Comment: "Check FFmpeg, the GPU encoder, screen capture and hotkeys; writes a report to Documents."
Name: "{autodesktop}\{#AppName}"; Filename: "{app}\{#AppExe}"; Parameters: "record"; WorkingDir: "{app}"; Tasks: desktopicon

[Run]
Filename: "{app}\{#AppExe}"; Parameters: "ffmpeg download"; Description: "Download FFmpeg now (about 100 MB, from gyan.dev). Jarvis records with it."; Flags: postinstall skipifsilent; Check: not FFmpegDownloaded
Filename: "{app}\{#AppExe}"; Parameters: "record"; WorkingDir: "{app}"; Description: "Start Jarvis"; Flags: postinstall skipifsilent nowait unchecked

[UninstallDelete]
Type: filesandordirs; Name: "{app}\_internal"

[Code]
const
  EnvironmentKey = 'Environment';

function FFmpegDownloaded: Boolean;
begin
  Result := FileExists(ExpandConstant('{localappdata}\Jarvis\ffmpeg\ffmpeg.exe'));
end;

{ The user's PATH is a ';'-separated list in HKCU\Environment. Entries compare without case. }
function PathHas(const Paths, Dir: String): Boolean;
begin
  Result := Pos(';' + Lowercase(Dir) + ';', ';' + Lowercase(Paths) + ';') > 0;
end;

procedure AddToPath(const Dir: String);
var
  Paths: String;
begin
  if not RegQueryStringValue(HKCU, EnvironmentKey, 'Path', Paths) then
    Paths := '';
  if PathHas(Paths, Dir) then
    Exit;
  if (Paths <> '') and (Paths[Length(Paths)] <> ';') then
    Paths := Paths + ';';
  RegWriteExpandStringValue(HKCU, EnvironmentKey, 'Path', Paths + Dir);
end;

procedure RemoveFromPath(const Dir: String);
var
  Paths: String;
  P: Integer;
begin
  if not RegQueryStringValue(HKCU, EnvironmentKey, 'Path', Paths) then
    Exit;
  Paths := ';' + Paths + ';';
  P := Pos(';' + Lowercase(Dir) + ';', Lowercase(Paths));
  if P = 0 then
    Exit;
  Delete(Paths, P, Length(Dir) + 1);
  RegWriteExpandStringValue(HKCU, EnvironmentKey, 'Path', Copy(Paths, 2, Length(Paths) - 2));
end;

procedure CurStepChanged(CurStep: TSetupStep);
begin
  if CurStep = ssPostInstall then
  begin
    if WizardIsTaskSelected('addtopath') then
      AddToPath(ExpandConstant('{app}'))
    else
      RemoveFromPath(ExpandConstant('{app}'));
  end;
end;

procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
var
  DataDir, ConfigDir: String;
begin
  if CurUninstallStep = usUninstall then
    RemoveFromPath(ExpandConstant('{app}'));
  if (CurUninstallStep = usPostUninstall) and not UninstallSilent then
  begin
    DataDir := ExpandConstant('{localappdata}\Jarvis');
    ConfigDir := ExpandConstant('{userappdata}\Jarvis');
    if (DirExists(DataDir) or DirExists(ConfigDir)) and
       (MsgBox('Also delete Jarvis'' settings, logs and the FFmpeg it downloaded?' + #13#10#13#10 +
               'Your saved clips are kept either way.', mbConfirmation, MB_YESNO or MB_DEFBUTTON2) = IDYES) then
    begin
      DelTree(DataDir, True, True, True);
      DelTree(ConfigDir, True, True, True);
    end;
  end;
end;
