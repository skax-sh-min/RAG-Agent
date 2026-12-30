@echo off
REM ASCII ONLY - do not add Korean text to this file. cmd.exe tracks a byte
REM offset while decoding it, and DBCS characters make that offset drift so
REM comment fragments get executed as commands. This happens even when the
REM file encoding matches the console code page.
REM
REM Runs the app from source with Maven (no Docker): loads .env, then
REM "mvnw spring-boot:run" on port 8081. Works from any folder, including a
REM double-click in Explorer: it moves to the project root first.
REM The sqlite-vec extension is bundled in the build, so .env needs no
REM SQLITE_VEC_EXTENSION_PATH on Windows x64.
chcp 65001 >nul
setlocal enabledelayedexpansion

REM project root = the folder above this script
cd /d "%~dp0.."

echo =======================================================
echo working directory: %CD%

set "ENV_FILE=.env"
REM No .env is fine: on a first run open /setup in a browser. An app started by
REM Maven is not supervised (Maven turns exit code 3 into 1), so Restart only
REM explains how.
if not exist "%ENV_FILE%" (
    echo NOTICE: no .env at %CD% - starting without environment variables. On a first run open /setup in a browser.
    goto :env_done
)

REM The project's Maven wrapper runs the build: it pins the Maven version
REM (.mvn\wrapper\maven-wrapper.properties), so no Maven install is needed.
REM Java 21 still is (JAVA_HOME or java on PATH).
if not exist "%CD%\mvnw.cmd" (
    echo ERROR: mvnw.cmd not found at %CD% - the Maven wrapper is missing.
    goto :end
)

echo Loading...
for /f "usebackq tokens=1,* delims==" %%A in (`findstr /v "^#" .env`) do SET %%A=%%B
:env_done

REM Development run: keep it away from the data of an installed app. Without this
REM both would open %USERPROFILE%\.rag-agent. A ./data folder in use still wins.
if not defined RAG_AGENT_HOME if not defined DATA_DIR if not exist "%CD%\data\memory.db" set "RAG_AGENT_HOME=%CD%\.rag-agent-dev"

REM overrides the .env value - change this line to use another port
set "SERVER_PORT=8081"

REM this script starts no Chroma server: with the chroma backend it must already run
set "VS_CHECK=%VECTORSTORE_TYPE%"
if not defined VECTORSTORE_TYPE set "VS_CHECK=sqlite-vec"
if /i not "%VS_CHECK%"=="sqlite-vec" (
    echo WARNING: VECTORSTORE_TYPE=%VECTORSTORE_TYPE% - this script does not start Chroma.
    echo          Chroma must already be running, or set VECTORSTORE_TYPE=sqlite-vec in .env.
)

echo =======================================================
echo Starting... port: !SERVER_PORT!
echo =======================================================

REM Makes a JDK 21 crash on Windows much less likely - see run_by_jar.cmd.
set "JVM_ARGS=-Dspring-boot.run.jvmArguments=-XX:StackShadowPages=38"

REM "call" is required: mvnw.cmd is a batch file, and without call this script
REM would end when Maven exits (the lines below would never run).
call "%CD%\mvnw.cmd" spring-boot:run "%JVM_ARGS%"
REM call "%CD%\mvnw.cmd" spring-boot:run "%JVM_ARGS%" >> run.log 2>&1

echo =======================================================
echo Done.
echo =======================================================

:end
endlocal
pause
