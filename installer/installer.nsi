; Homestead installer (NSIS 3.x)
; Per-user install — no administrator rights required.
; Installs to %LOCALAPPDATA%\Homestead and creates an
; Add/Remove Programs entry.

!define APP_NAME "Homestead"
!define APP_VERSION "2.11.0"
!define APP_PUBLISHER "Shawn Rodis"
!define APP_URL "https://github.com/shawnrodis/Homestead"

Name "${APP_NAME} ${APP_VERSION}"
; Version resource on the installer itself (patched
; 2026-12-28): an anonymous unsigned Setup exe is exactly
; what SmartScreen/Defender heuristics distrust most.
VIProductVersion "2.11.0.0"
VIAddVersionKey "ProductName" "${APP_NAME}"
VIAddVersionKey "CompanyName" "${APP_PUBLISHER}"
VIAddVersionKey "FileDescription" "Homestead Setup"
VIAddVersionKey "FileVersion" "${APP_VERSION}"
VIAddVersionKey "ProductVersion" "${APP_VERSION}"
VIAddVersionKey "LegalCopyright" "Copyright (C) 2026 ${APP_PUBLISHER}"
OutFile "Homestead-Setup-v${APP_VERSION}.exe"
InstallDir "$LOCALAPPDATA\Homestead"
RequestExecutionLevel user
ShowInstDetails show
; Per-file LZMA (patched 2026-12-31, was solid since
; 2026-12-24): solid compression made every bsdiff delta
; the size of the whole installer (measured 33.5 MB delta
; vs 33.5 MB full), because one changed byte recompresses
; the single stream. Per-file, the unchanged FFmpeg block
; is byte-identical between patches and only the changed
; Homestead.exe block rides the delta. The full installer
; grows a little; delta updates shrink a lot. Silent
; auto-update is unaffected either way.
SetCompressor lzma
SetCompressorDictSize 64

!include "MUI2.nsh"
!define MUI_ABORTWARNING
!define MUI_ICON "..\assets\Homestead5.ico"
!define MUI_UNICON "..\assets\Homestead5.ico"
!insertmacro MUI_PAGE_WELCOME
!insertmacro MUI_PAGE_DIRECTORY
!insertmacro MUI_PAGE_COMPONENTS
!insertmacro MUI_PAGE_INSTFILES
!define MUI_FINISHPAGE_RUN "$INSTDIR\Homestead.exe"
!define MUI_FINISHPAGE_RUN_TEXT "Launch Homestead"
!insertmacro MUI_PAGE_FINISH
!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES
!insertmacro MUI_LANGUAGE "English"

Section "Homestead" SecApp
  SectionIn RO  ; required — cannot be unchecked
  ; Companion service: same exe is the SYSTEM service and locks the
  ; file. Stop it before replacing, restart after. Since v2.6.0
  ; signed-in users may start/stop it, so no admin prompt; a
  ; silent (auto-update) install NEVER prompts - the update
  ; helper owns the elevation fallback for older services.
  nsExec::ExecToStack 'sc.exe query HomesteadService'
  Pop $0
  Pop $1
  StrCmp $0 "0" 0 svc_stop_done
    nsExec::ExecToStack 'sc.exe stop HomesteadService'
    Pop $0
    Pop $1
    StrCmp $0 "0" svc_stop_wait
    StrCmp $0 "1062" svc_stop_done
    IfSilent svc_stop_done
    ExecShellWait "runas" "sc.exe" "stop HomesteadService" SW_HIDE
  svc_stop_wait:
    ; Wait for STOPPED (up to 30 s): starting while still
    ; stopping returns 1056, then the service finishes
    ; stopping and nothing starts it (2026-12-28).
    StrCpy $2 0
  svc_stop_poll:
    nsExec::ExecToStack 'cmd /c sc.exe query HomesteadService | find "STOPPED"'
    Pop $0
    Pop $1
    StrCmp $0 "0" svc_stop_done
    IntOp $2 $2 + 1
    IntCmp $2 60 svc_stop_done
    Sleep 500
    Goto svc_stop_poll
  svc_stop_done:
  SetOutPath "$INSTDIR"
  ; Stage-then-swap, never delete the only copy: extract to
  ; Homestead.exe.new FIRST and prove it landed before the
  ; installed exe is touched. The old order (rename exe to
  ; .old, extract, delete .old unconditionally) deleted the
  ; only copy when extraction was blocked/failed — exe gone
  ; with no Defender history entry for it (field
  ; 2026-12-28 23:02; the block that evening was on the
  ; downloaded .part, not the installed exe). A second GUI
  ; instance (or the service) locks the exe, but Windows
  ; allows renaming a running exe, so the swap itself is
  ; rename .exe->.old, rename .new->.exe, verify, and only
  ; then delete .old; any failure restores .old.
  Delete "$INSTDIR\Homestead.exe.new"
  ClearErrors
  File /oname=Homestead.exe.new "Homestead.exe"
  IfErrors exe_stage_failed
  IfFileExists "$INSTDIR\Homestead.exe.new" exe_staged exe_stage_failed
  exe_stage_failed:
    DetailPrint "Could not extract the new Homestead.exe — keeping the installed copy."
    Delete "$INSTDIR\Homestead.exe.new"
    Abort "Homestead update aborted: new exe could not be written. The installed copy was left untouched."
  exe_staged:
  Delete "$INSTDIR\Homestead.exe.old"
  Rename "$INSTDIR\Homestead.exe" "$INSTDIR\Homestead.exe.old"
  ClearErrors
  Rename "$INSTDIR\Homestead.exe.new" "$INSTDIR\Homestead.exe"
  IfErrors exe_swap_failed
  IfFileExists "$INSTDIR\Homestead.exe" exe_swapped exe_swap_failed
  exe_swap_failed:
    DetailPrint "Swap failed — restoring the previous Homestead.exe."
    Delete "$INSTDIR\Homestead.exe.new"
    Rename "$INSTDIR\Homestead.exe.old" "$INSTDIR\Homestead.exe"
    Abort "Homestead update aborted during swap. The previous exe was restored."
  exe_swapped:
  Delete "$INSTDIR\Homestead.exe.old"
  ; Icon file beside the exe: shortcuts and DisplayIcon point at
  ; this newly-named .ico instead of the exe, so Windows drops
  ; the shell-cached old icon instead of keeping it for the same
  ; exe path. Homestead5.ico is the backgroundless house artwork
  ; (no tile) used across Windows; remove the older sidecars.
  Delete "$INSTDIR\Homestead.ico"
  Delete "$INSTDIR\Homestead2.ico"
  Delete "$INSTDIR\Homestead3.ico"
  Delete "$INSTDIR\Homestead4.ico"
  File "..\assets\Homestead5.ico"
  ; Bundled FFmpeg 7.1.1 (gyan.dev essentials build, GPL v3 — see the
  ; licenses folder): installed NEXT TO the app exe, which is where
  ; the app looks for it first, so live camera previews just work.
  File "..\assets\ffmpeg.exe"
  ; Bundled official PawnIO driver installer (signed, GPL-2.0,
  ; redistributed unmodified — see licenses\PawnIO.txt). CPU
  ; package watts live in an MSR only ring 0 can read; PawnIO is
  ; the signed HVCI-compatible driver LibreHardwareMonitor uses
  ; instead of blocklisted WinRing0. Restricted edition only
  ; (signed modules only; never -unrestricted).
  File "..\assets\PawnIO_setup.exe"
  SetOutPath "$INSTDIR\licenses"
  File "..\licenses\FFmpeg-LICENSE.txt"
  File "..\licenses\PawnIO.txt"
  File "..\assets\pawnio\COPYING"
  File "..\LICENSE"
  SetOutPath "$INSTDIR"
  WriteUninstaller "$INSTDIR\Uninstall.exe"

  ; Add/Remove Programs entry (per-user).
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\Homestead" "DisplayName" "${APP_NAME}"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\Homestead" "DisplayVersion" "${APP_VERSION}"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\Homestead" "Publisher" "${APP_PUBLISHER}"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\Homestead" "URLInfoAbout" "${APP_URL}"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\Homestead" "UninstallString" "$\"$INSTDIR\Uninstall.exe$\""
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\Homestead" "DisplayIcon" "$INSTDIR\Homestead5.ico"
  WriteRegDWORD HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\Homestead" "EstimatedSize" 108323

  ; Start Menu shortcuts (per-user).
  CreateDirectory "$SMPROGRAMS\Homestead"
  CreateShortcut "$SMPROGRAMS\Homestead\Homestead.lnk" "$INSTDIR\Homestead.exe" "" "$INSTDIR\Homestead5.ico" 0
  CreateShortcut "$SMPROGRAMS\Homestead\Uninstall.lnk" "$INSTDIR\Uninstall.exe"
  ; PawnIO driver: install only if absent (one admin prompt,
  ; same as the service stop/start above). Failure or a declined
  ; prompt is not fatal — the app installs and CPU watts hide.
  ; The marker records that WE installed it, so uninstall only
  ; removes a driver we put there, never another tool's.
  ReadRegStr $2 HKLM "SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\PawnIO" "DisplayVersion"
  StrCmp $2 "" 0 pawnio_present
    ; Silent auto-update installs never prompt for the driver:
    ; first-install (interactive) step only, updates must not
    ; block on UAC. CPU watts hide until a manual install.
    IfSilent pawnio_silent_skip
    DetailPrint "Installing PawnIO driver for CPU wattage (admin prompt)..."
    ExecShellWait "runas" "$INSTDIR\PawnIO_setup.exe" "-install -silent" SW_HIDE
    ReadRegStr $2 HKLM "SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\PawnIO" "DisplayVersion"
    StrCmp $2 "" pawnio_failed
      FileOpen $3 "$INSTDIR\pawnio-by-homestead.txt" w
      FileWrite $3 "PawnIO $2 installed by Homestead for CPU wattage.$\r$\n"
      FileClose $3
      DetailPrint "PawnIO $2 installed."
      Goto pawnio_done
    pawnio_failed:
      DetailPrint "PawnIO not installed (declined or failed) - CPU wattage will hide; everything else works."
      Goto pawnio_done
  pawnio_present:
    DetailPrint "PawnIO $2 already installed - leaving it as is."
    Goto pawnio_done
  pawnio_silent_skip:
    DetailPrint "Silent install: PawnIO not installed (no admin prompt during auto-update)."
  pawnio_done:
  ; A service still RUNNING here never stopped (1052
  ; NOT_STOPPABLE even elevated, field 2026-12-28): sc start
  ; would just return 1056 and the OLD binary would keep
  ; serving forever. The freshly installed exe hard-restarts
  ; it elevated onto itself (one UAC ask, manual installs
  ; only — silent auto-update's helper owns elevation).
  nsExec::ExecToStack 'cmd /c sc.exe query HomesteadService | find "RUNNING"'
  Pop $0
  Pop $1
  StrCmp $0 "0" 0 svc_start
    IfSilent svc_start_done
    DetailPrint "Companion service still running on the old build - restarting it onto the new build (admin prompt)..."
    ExecShellWait "runas" "$INSTDIR\Homestead.exe" "--hard-restart-service" SW_HIDE
    Goto svc_start_done
  svc_start:
  nsExec::ExecToStack 'sc.exe query HomesteadService'
  Pop $0
  Pop $1
  StrCmp $0 "0" 0 svc_start_done
    nsExec::ExecToStack 'sc.exe start HomesteadService'
    Pop $0
    Pop $1
    StrCmp $0 "0" svc_start_done
    StrCmp $0 "1056" svc_start_done
    IfSilent svc_start_done
    ExecShellWait "runas" "sc.exe" "start HomesteadService" SW_HIDE
  svc_start_done:
SectionEnd

Section "Desktop Icon" SecDesktop
  CreateShortcut "$DESKTOP\Homestead.lnk" "$INSTDIR\Homestead.exe" "" "$INSTDIR\Homestead5.ico" 0
SectionEnd

!insertmacro MUI_FUNCTION_DESCRIPTION_BEGIN
  !insertmacro MUI_DESCRIPTION_TEXT ${SecApp} "Installs the application and Start Menu shortcuts. Also installs the signed PawnIO driver (one admin prompt) if absent, so CPU wattage can be measured; declining is fine, the gauge just hides CPU watts."
  !insertmacro MUI_DESCRIPTION_TEXT ${SecDesktop} "Adds a Homestead icon to your desktop."
!insertmacro MUI_FUNCTION_DESCRIPTION_END

Section "Uninstall"
  ; Remove PawnIO only if Homestead installed it (marker file);
  ; a pre-existing driver belongs to other tools and stays.
  IfFileExists "$INSTDIR\pawnio-by-homestead.txt" 0 pawnio_keep
    ExecShellWait "runas" "$INSTDIR\PawnIO_setup.exe" "-uninstall -silent" SW_HIDE
    Delete "$INSTDIR\pawnio-by-homestead.txt"
  pawnio_keep:
  ; Remove the Companion service too (one admin prompt).
  nsExec::ExecToStack 'sc.exe query HomesteadService'
  Pop $0
  Pop $1
  StrCmp $0 "0" 0 +5
    ExecShellWait "runas" "$INSTDIR\Homestead.exe" "--uninstall-service" SW_HIDE
    Sleep 2000
  Delete "$INSTDIR\Homestead.exe"
  Delete "$INSTDIR\Homestead.ico"
  Delete "$INSTDIR\Homestead2.ico"
  Delete "$INSTDIR\Homestead3.ico"
  Delete "$INSTDIR\Homestead4.ico"
  Delete "$INSTDIR\Homestead5.ico"
  Delete "$INSTDIR\ffmpeg.exe"
  Delete "$INSTDIR\PawnIO_setup.exe"
  Delete "$INSTDIR\licenses\FFmpeg-LICENSE.txt"
  Delete "$INSTDIR\licenses\PawnIO.txt"
  Delete "$INSTDIR\licenses\COPYING"
  Delete "$INSTDIR\licenses\LICENSE"
  RMDir "$INSTDIR\licenses"
  Delete "$INSTDIR\Uninstall.exe"
  RMDir "$INSTDIR"

  DeleteRegKey HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\Homestead"

  Delete "$SMPROGRAMS\Homestead\Homestead.lnk"
  Delete "$SMPROGRAMS\Homestead\Uninstall.lnk"
  RMDir "$SMPROGRAMS\Homestead"

  Delete "$DESKTOP\Homestead.lnk"
  ; Autostart artifacts: Startup shortcut (current) and the
  ; legacy Run-key value, whichever this install used.
  Delete "$SMSTARTUP\Homestead.lnk"
  DeleteRegValue HKCU "Software\Microsoft\Windows\CurrentVersion\Run" "Homestead"
SectionEnd
