@echo off
REM ASCII ONLY - do not add Korean text to this file. cmd.exe tracks a byte
REM offset while decoding it, and DBCS characters make that offset drift so
REM comment fragments get executed as commands. This happens even when the
REM file encoding matches the console code page.
REM
REM Runs an already built jar (no Docker): loads .env, copies the newest
REM target\rag-agent-X.Y.Z.jar to run\rag-agent.jar and runs that. Pass -b
REM to build first, or -cb to clean and build first; the build runs the tests
REM unless -st is added (-DskipTests). Works from any folder, including a
REM double-click in Explorer: it moves to the project root first.
REM The sqlite-vec extension is bundled in the jar, so .env needs no
REM SQLITE_VEC_EXTENSION_PATH on Windows x64.
chcp 65001 >nul
setlocal enabledelayedexpansion

set "BUILD_MODE="
set "SKIP_TESTS="
:parse_args
if "%~1"=="" goto :args_done
if /i "%~1"=="-h" goto :help
if /i "%~1"=="--help" goto :help
if /i "%~1"=="-b" goto :opt_build
if /i "%~1"=="--build" goto :opt_build
if /i "%~1"=="-cb" goto :opt_clean
if /i "%~1"=="--clean-build" goto :opt_clean
if /i "%~1"=="-st" goto :opt_skip
if /i "%~1"=="--skip-test" goto :opt_skip
if /i "%~1"=="--skip-tests" goto :opt_skip
goto :bad_args
:opt_build
if defined BUILD_MODE goto :bad_args
set "BUILD_MODE=build"
goto :next_arg
:opt_clean
if defined BUILD_MODE goto :bad_args
set "BUILD_MODE=clean"
goto :next_arg
:opt_skip
if defined SKIP_TESTS goto :bad_args
set "SKIP_TESTS=1"
:next_arg
REM shift /1 keeps %0: %~dp0 below must still be this script
shift /1
goto :parse_args

:args_done
REM -st only changes how the jar is built, so it needs -b or -cb.
if defined SKIP_TESTS if not defined BUILD_MODE goto :skip_needs_build
REM project root = the folder above this script
cd /d "%~dp0.."

echo =======================================================
echo working directory: %CD%

set "ENV_FILE=.env"
set "NO_ENV_FILE="
REM No .env is fine: on a first run the browser setup wizard (/setup) asks for the
REM minimum and keeps the settings in the app database. The setup code and the
REM addresses to open are printed in the app log banner below.
if exist "%ENV_FILE%" (
    echo Loading...
    for /f "usebackq tokens=1,* delims==" %%A in (`findstr /v "^#" .env`) do SET %%A=%%B
) else (
    echo NOTICE: no .env at %CD% - starting without environment variables. On a first run open /setup in a browser.
    set "NO_ENV_FILE=1"
)

REM Pass the folders as absolute paths: app-launcher stores the text of these
REM variables when the app registers, and a relative path does not say which
REM folder it is. A ./data folder in use is left alone - setting the home then
REM would open an empty new folder (docs\design\APP_HOME_DESIGN.md).
if defined DATA_DIR if not "!DATA_DIR:~0,1!"=="~" for %%I in ("!DATA_DIR!") do set "DATA_DIR=%%~fI"
if defined RAG_AGENT_HOME if not "!RAG_AGENT_HOME:~0,1!"=="~" for %%I in ("!RAG_AGENT_HOME!") do set "RAG_AGENT_HOME=%%~fI"
REM MOVED-TO.txt is left by --move-home and holds the new home.
if not defined RAG_AGENT_HOME if not defined DATA_DIR if not exist "%CD%\data\memory.db" if exist "%CD%\data\MOVED-TO.txt" set /p RAG_AGENT_HOME=<"%CD%\data\MOVED-TO.txt"
if not defined RAG_AGENT_HOME if not defined DATA_DIR if not exist "%CD%\data\memory.db" if not exist "%CD%\data\documents" set "RAG_AGENT_HOME=%USERPROFILE%\.rag-agent"

set "SERVER_PORT=8081"

if defined BUILD_MODE (
    REM The project's Maven wrapper builds: it pins the Maven version
    REM (.mvn\wrapper\maven-wrapper.properties). Java 21 is still needed.
    if not exist "%CD%\mvnw.cmd" (
        echo ERROR: mvnw.cmd not found at %CD% - the Maven wrapper is missing.
        set "EXIT_CODE=1"
        goto :end
    )
    set "MVN_ARGS="
    if defined SKIP_TESTS set "MVN_ARGS=-DskipTests"
    if "!BUILD_MODE!"=="clean" (
        call "%CD%\mvnw.cmd" clean package !MVN_ARGS!
    ) else (
        call "%CD%\mvnw.cmd" package !MVN_ARGS!
    )
    if errorlevel 1 (
        echo ERROR: build failed; the application will not start.
        set "EXIT_CODE=1"
        goto :end
    )
)

REM Older builds also wrote rag-agent-X.Y.Z-launcher.jar next to the app jar (the
REM launcher now lives in app-launcher) - still skip one left in target.
REM /o:d lists oldest first, so the last match is the newest build.
set "JAR_NAME="
if defined BUILD_MODE (
    REM Maven records the version of the jar just built, even if an older
    REM version in target has a newer timestamp.
    if exist "%CD%\target\maven-archiver\pom.properties" (
        for /f "tokens=1,* delims==" %%A in ('findstr /b /c:"version=" "%CD%\target\maven-archiver\pom.properties"') do set "JAR_NAME=rag-agent-%%B.jar"
    )
    if not defined JAR_NAME (
        echo ERROR: cannot determine the built jar version.
        set "EXIT_CODE=1"
        goto :end
    )
    if not exist "%CD%\target\!JAR_NAME!" (
        echo ERROR: built jar not found: target\!JAR_NAME!
        set "EXIT_CODE=1"
        goto :end
    )
) else (
for /f "delims=" %%f in ('dir /b /o:d "%CD%\target\rag-agent-*.jar" 2^>nul') do (
    set "STEM=%%~nf"
    if /i not "!STEM:~-9!"=="-launcher" set "JAR_NAME=%%~nxf"
)
)
if defined JAR_NAME echo JAR_NAME=!JAR_NAME!
REM No build output, but a previously copied run\rag-agent.jar exists: run that
REM one instead of failing. This is the "mvn clean, then start again without
REM rebuilding" case - the copy would have nothing to copy from.
set "SKIP_COPY="
if not defined JAR_NAME (
    if exist "%CD%\run\rag-agent.jar" (
        echo.
        echo NOTICE: no rag-agent-*.jar under %CD%\target
        echo         running the existing run\rag-agent.jar instead ^(no copy^).
        echo         To run the latest build, stop and run: mvnw clean package -DskipTests
        echo.
        REM timeout fails when stdin is redirected; fall back to ping.
        timeout /t 3 /nobreak >nul 2>&1 || ping -n 4 127.0.0.1 >nul 2>&1
        set "SKIP_COPY=1"
        set "JAR_NAME=rag-agent.jar (existing)"
    ) else (
        echo ERROR: no rag-agent-*.jar under %CD%\target and no run\rag-agent.jar - build it first.
        set "EXIT_CODE=1"
        goto :end
    )
)

REM this script starts no Chroma server: with the chroma backend it must already run.
REM When it is not set, the vector store is chosen in the setup wizard or settings (default sqlite-vec).
set "VS_CHECK=%VECTORSTORE_TYPE%"
if not defined VECTORSTORE_TYPE set "VS_CHECK=sqlite-vec"
if /i not "%VS_CHECK%"=="sqlite-vec" (
    echo WARNING: VECTORSTORE_TYPE=%VECTORSTORE_TYPE% - this script does not start Chroma.
    echo          Chroma must already be running, or set VECTORSTORE_TYPE=sqlite-vec in .env.
)

echo =======================================================
echo Starting... !JAR_NAME!  port: !SERVER_PORT!
echo =======================================================

REM "cp" is not a Windows command; "copy" does not create the target folder.
if not defined SKIP_COPY (
    if not exist "%CD%\run" mkdir "%CD%\run"
    copy /Y "%CD%\target\!JAR_NAME!" "%CD%\run\rag-agent.jar" >nul
    if errorlevel 1 (
        echo ERROR: failed to copy the jar. A running app may be locking run\rag-agent.jar.
        set "EXIT_CODE=1"
        goto :end
    )
)

REM -D must precede -jar, otherwise it is passed to the app and ignored.
REM stdout/stderr.encoding are what actually control console+redirect output
REM on JDK 19+; file.encoding alone does not.
set "JAVA_ENC=-Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8"

REM JDK 21 on Windows can die without a log or an hs_err file (exit code
REM 0xC0000005) when a virtual thread pauses deep in its stack and resumes on
REM another thread. More shadow pages make that much less likely: the default
REM is 8 and 38 is the most this JDK accepts. How to recognize it:
REM docs\OPERATOR_MANUAL.md, chapter 8.
set "JAVA_STACK=-XX:StackShadowPages=38"

REM Supervised run: exit code 3 means "restart me" (the Restart button in settings
REM and in the setup wizard). Any other exit code ends the script.
set "RAG_AGENT_SUPERVISED=1"
:run_app
java %JAVA_ENC% %JAVA_STACK% -jar "run\rag-agent.jar"
set "EXIT_CODE=!ERRORLEVEL!"
if "!EXIT_CODE!"=="3" (
    echo =======================================================
    echo Restarting ^(exit code 3^)...
    echo =======================================================
    goto :run_app
)
REM java %JAVA_ENC% %JAVA_STACK% -jar "run\rag-agent.jar" >> run.log 2>&1

echo =======================================================
echo Done.
echo =======================================================

:end
pause
if not defined EXIT_CODE set "EXIT_CODE=0"
endlocal & exit /b %EXIT_CODE%

:help
echo Usage: %~nx0 [OPTIONS]
echo   -b,  --build        Build with mvnw package, then run the jar.
echo   -cb, --clean-build  Build with mvnw clean package, then run the jar.
echo   -st, --skip-test    Add -DskipTests to the build (skip the tests). Needs -b or -cb.
echo                       --skip-tests is accepted too.
echo                       Without it the build runs the tests.
echo   -h,  --help         Show this help.
echo   No option: run the existing jar.
echo   Example: %~nx0 -cb -st
endlocal & exit /b 0

:skip_needs_build
echo ERROR: -st/--skip-test only applies to a build - add -b or -cb. 1>&2
endlocal & exit /b 1

:bad_args
echo ERROR: unknown or conflicting options. Use --help for usage. 1>&2
endlocal & exit /b 1
