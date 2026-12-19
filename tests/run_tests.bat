@echo off
setlocal enabledelayedexpansion
cd /d "%~dp0.."

set "DO_PAUSE=1"
if /i "%~1"=="--no-pause" set "DO_PAUSE=0"
if /i "%~2"=="--no-pause" set "DO_PAUSE=0"

echo ================================================================================
echo           MC CLUSTER ORCHESTRATOR - FULL UNIT TEST SUITE
echo ================================================================================
echo.

if not exist "tests\bin" mkdir "tests\bin"

echo [Compiling Test Harnesses] Compiling domain-separated test classes...
dir /b /s "src\*.java" > "tests\bin\sources.txt"
javac --release 21 -encoding UTF-8 -cp "tests\common;tests\local;tests\backblaze;tests\playit;src" -d "tests\bin" @"tests\bin\sources.txt" ^
  tests\common\*.java ^
  tests\local\*.java ^
  tests\backblaze\*.java ^
  tests\playit\*.java
set "COMPILE_ERR=%ERRORLEVEL%"
if exist "tests\bin\sources.txt" del "tests\bin\sources.txt"

if %COMPILE_ERR% neq 0 (
    echo [ERROR] Compilation failed.
    if "%DO_PAUSE%"=="1" pause
    exit /b %COMPILE_ERR%
)
echo [OK] All domain test suites compiled cleanly.
echo.

set PASSED_COUNT=0
set FAILED_COUNT=0
set "TEST_LOGS_DIR=%TEMP%\mc_cluster_test_logs_%RANDOM%"
if not exist "%TEST_LOGS_DIR%" mkdir "%TEST_LOGS_DIR%"

echo [DOMAIN 1] Local Offline, Packaging and Lifecycle Tests (tests/local/)
echo --------------------------------------------------------------------------------
call :run_test TestSecretLeakSanitizer "Personal Secret Leak and Git Tracking Sanitizer"
call :run_test TestStarterPackLifecycle "Starter Pack Offline Export/Import Lifecycle"
call :run_test TestAdminOnboarding "First-Time Admin Onboarding and Server Adoption"
call :run_test TestJsonParsing "JSON Parsing and Boolean Extraction"
call :run_test TestDirectVersionComparator "Direct SemVer Hierarchy Invariants"
call :run_test TestDirectWorldEmpty "Direct World Population and Chunk Boundary Sniffer"
call :run_test TestDirectWorldSafety "Dual Persistence and level.dat Conflict Guard"
call :run_test TestZipDestinationSafety "ZIP Destination Containment and Symlink Guard"
call :run_test TestCleanupReporting "Local-Only and Cloud Cleanup Reporting"
call :run_test TestRuntimeLogging "Runtime Logging Format, Section Breaks, and Titled Test Logs"
call :run_test TestPaperCoreLifecycle "Paper Core Selection, Manifest Pinning, and Forced Co-Host Sync"
call :run_test TestClusterGuardUpdater "Release-Based ClusterGuard Provisioning, Upgrades, and Local Fallback"
call :run_test TestToolDownloader "Verified Third-Party Tool Bootstrapping and Zip-Slip Guards"

echo.
echo [DOMAIN 2] Backblaze B2, Concurrency and Quota Protection Tests (tests/backblaze/)
echo --------------------------------------------------------------------------------
call :run_test TestCredentialIsolation "Credential Isolation and B2 Remote Target"
call :run_test TestRcloneFlagIntegrity "Rclone Command Construction and Flag Integrity"
call :run_test TestLockTombstoneCompatibility "Lock Tombstone Dual-Architecture Compatibility"
call :run_test TestStopSignalThrottling "Sixty-Second Stop-Signal Throttling"
call :run_test TestEmergencyModeLifecycle "Persistent Emergency Mode Reservation"
call :run_test TestFailClosedLockRetention "Fail-Closed Lock Retention and Teardown"
call :run_test TestDirectQuotaProtection "Direct Quota Protection and Egress Guard"
call :run_test TestDirectLockProtocol "Direct Lock Protocol and Distributed Quiescence"
call :run_test TestStaleHostLifecycle "Stale-Host Fail-Stop and Lease Lifecycle Invariants"
call :run_test TestPersistentRecoveryProtocol "Persistent Recovery, Migration, Force Unlock and Version Gate"
call :run_test TestOutageAndFlushInvariants "Outage Resilience, Paper Flush Sync and Process Safety Guards"

echo.
echo [DOMAIN 3] Playit Anycast Tunnel Resolution Tests (tests/playit/)
echo --------------------------------------------------------------------------------
call :run_test TestPlayitTunnelParsing "Playit Anycast Tunnel SRV and Binary Resolution"

echo.
echo ================================================================================
echo                            TEST SCOREBOARD
echo ================================================================================
echo Total Test Suites Executed : 25
echo Passed                     : !PASSED_COUNT!
echo Failed                     : !FAILED_COUNT!
echo.
if !FAILED_COUNT! gtr 0 (
    echo Failed Test Suites:
    if exist "%TEST_LOGS_DIR%\failed_tests.txt" type "%TEST_LOGS_DIR%\failed_tests.txt"
    echo.
)

if exist "%TEST_LOGS_DIR%" rd /s /q "%TEST_LOGS_DIR%"
if !FAILED_COUNT! equ 0 (
    echo [STATUS] ALL 25 DOMAIN UNIT TESTS PASSED WITH 100%% SUCCESS.
    echo ================================================================================
    if "%DO_PAUSE%"=="1" pause
    exit /b 0
) else (
    echo [STATUS] ONE OR MORE UNIT TESTS FAILED.
    echo ================================================================================
    if "%DO_PAUSE%"=="1" pause
    exit /b 1
)

:run_test
set "TEST_CLASS=%1"
set "TEST_NAME=%~2"
java -Dcluster.logs.dir="%TEST_LOGS_DIR%" -cp "tests\bin" %TEST_CLASS%
set "TEST_EXIT=!ERRORLEVEL!"
if !TEST_EXIT! equ 0 (
    set /a PASSED_COUNT+=1
) else (
    set /a FAILED_COUNT+=1
    echo [FAIL] !TEST_NAME! exited with code !TEST_EXIT!
    >> "%TEST_LOGS_DIR%\failed_tests.txt" echo   - !TEST_CLASS! : !TEST_NAME! [exit !TEST_EXIT!]
)
goto :eof