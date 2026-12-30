#!/bin/sh
set -e

# windows_run_by_jar_cmd_no_docker.cmd 의 macOS 판.
# Docker 없이 .env 를 로드해 target/rag-agent-*.jar 를 실행한다.
# -b 는 빌드 후 실행, -cb 는 클린 빌드 후 실행한다. 빌드는 테스트를 수행하고, -st 를 더하면 -DskipTests 로 건너뛴다.

# 도움말은 .env 나 Maven 없이도 볼 수 있다.
usage() {
  echo "사용법: $(basename "$0") [옵션]"
  echo "  -b,  --build        mvnw package 로 빌드한 뒤 JAR 실행"
  echo "  -cb, --clean-build  mvnw clean package 로 빌드한 뒤 JAR 실행"
  echo "  -st, --skip-test    빌드에 -DskipTests 를 더한다(테스트를 건너뜀). -b 또는 -cb 와 함께 쓴다"
  echo "                      (--skip-tests 도 받는다) 없으면 빌드가 테스트를 수행한다"
  echo "  -h,  --help         도움말 표시"
  echo "  옵션 없음: 기존 JAR 실행"
  echo "  예: $(basename "$0") -cb -st"
}
BUILD_MODE=""
SKIP_TESTS=""
while [ "$#" -gt 0 ]; do
  case "$1" in
    -b|--build|-cb|--clean-build)
      if [ -n "$BUILD_MODE" ]; then
        echo "오류: -b 와 -cb 는 하나만 지정하세요. --help 로 사용법을 확인하세요." >&2
        exit 1
      fi
      case "$1" in -b|--build) BUILD_MODE=build ;; *) BUILD_MODE=clean ;; esac
      ;;
    -st|--skip-test|--skip-tests)
      if [ -n "$SKIP_TESTS" ]; then
        echo "오류: -st 를 두 번 지정했습니다. --help 로 사용법을 확인하세요." >&2
        exit 1
      fi
      SKIP_TESTS=1
      ;;
    -h|--help) usage; exit 0 ;;
    *)
      echo "오류: 알 수 없는 옵션입니다: $1. --help 로 사용법을 확인하세요." >&2
      exit 1
      ;;
  esac
  shift
done
# -st 는 빌드 방법만 바꾸므로 빌드 옵션 없이 쓰면 아무 뜻이 없다 — 조용히 무시하지 않고 알린다.
if [ -n "$SKIP_TESTS" ] && [ -z "$BUILD_MODE" ]; then
  echo "오류: -st/--skip-test 는 빌드할 때만 쓸 수 있습니다. -b 또는 -cb 를 함께 지정하세요." >&2
  exit 1
fi

SCRIPT_DIR=$(CDPATH= cd "$(dirname "$0")" && pwd)
cd "$SCRIPT_DIR/.."

echo "======================================================="
echo "현재 경로: $(pwd)"

# .cmd 의 `chcp 65001` 대응. Java 18+ 는 file.encoding 이 UTF-8 이지만 콘솔 출력 인코딩은
# 로케일을 따르므로, 로케일이 비어 있으면(cron/CI 등 비대화형 셸) 한글 로그가 깨진다.
if [ -z "$LANG" ] && [ -z "$LC_ALL" ]; then
  LANG=ko_KR.UTF-8
  export LANG
fi

ENV_FILE=".env"

if [ -f "$ENV_FILE" ]; then
  echo ".env 환경변수를 로딩합니다..."
  # 셸이 직접 읽으므로 값에 공백이 있으면 따옴표로 감싸야 한다(예: FOO="a b").
  # 인용 없는 `FOO=a b` 는 b 를 명령으로 실행하려 해 실패한다.
  set -a; . "./$ENV_FILE"; set +a
else
  # .env 없이도 뜬다 — 첫 실행이면 브라우저의 첫 실행 마법사(/setup)가 필요한 것만 묻고, 설정은 앱의 DB 에 남는다
  # (FIRST_RUN_SETUP_DESIGN). 확인 코드와 열 주소는 아래 앱 로그의 배너에 나온다.
  echo "알림: $ENV_FILE 파일이 없습니다 — 환경변수 없이 띄웁니다. 첫 실행이면 브라우저로 /setup 을 여세요."
  NO_ENV_FILE=1
fi

# 앱 홈을 절대 경로로 정해 넘긴다 — app-launcher 에 등록할 때 환경변수의 글자가 그대로 남으므로 상대 경로로는 어느 폴더인지 알 수 없다
# (APP_HOME_DESIGN §6). 쓰던 ./data 를 여는 배포에서는 정하지 않는다: 정하면 빈 새 폴더가 열린다.
absolute() {
  case "$1" in
    /*|"~"*|[A-Za-z]:*) printf '%s' "$1" ;;
    *) printf '%s/%s' "$(pwd)" "${1#./}" ;;
  esac
}
if [ -n "$DATA_DIR" ]; then
  DATA_DIR=$(absolute "$DATA_DIR")
  export DATA_DIR
fi
if [ -n "$RAG_AGENT_HOME" ]; then
  RAG_AGENT_HOME=$(absolute "$RAG_AGENT_HOME")
  export RAG_AGENT_HOME
elif [ -z "$DATA_DIR" ] && [ ! -f data/memory.db ]; then
  if [ -f data/MOVED-TO.txt ]; then
    RAG_AGENT_HOME=$(cat data/MOVED-TO.txt)   # --move-home 이 남긴 새 위치
    export RAG_AGENT_HOME
  elif [ -n "$HOME" ] && [ ! -d data/documents ]; then
    RAG_AGENT_HOME="$HOME/.rag-agent"
    export RAG_AGENT_HOME
  fi
fi

# .cmd 와 동일하게 .env 값을 덮어써서 8081 로 띄운다(다른 포트를 쓰려면 이 줄을 수정).
SERVER_PORT=8081
export SERVER_PORT

if [ -n "$BUILD_MODE" ]; then
  # 빌드는 프로젝트의 Maven Wrapper 로 한다 — Maven 버전이 .mvn/wrapper/maven-wrapper.properties 에 고정돼 PC 마다 같다.
  # git 이 mvnw 를 실행 권한 없이 들고 있어 ./mvnw 대신 sh 로 부른다. Java 21 은 여전히 필요하다(JAVA_HOME 또는 PATH).
  if [ ! -f ./mvnw ]; then
    echo "오류: Maven Wrapper(./mvnw)를 찾을 수 없습니다. 프로젝트 루트에서 실행하고 있는지 확인하세요." >&2
    exit 1
  fi
  MVN_ARGS=""
  [ -z "$SKIP_TESTS" ] || MVN_ARGS="-DskipTests"
  # MVN_ARGS 는 비었거나 단어 하나라 일부러 따옴표 없이 펼친다(비었을 때 빈 인자를 넘기지 않게).
  if [ "$BUILD_MODE" = clean ]; then
    sh ./mvnw clean package $MVN_ARGS
  else
    sh ./mvnw package $MVN_ARGS
  fi
fi

# target 폴더에서 실행 대상 JAR 검색.
# *.jar.original(Boot 재패키징 전 원본)은 glob 에 걸리지 않고, 여러 개면 가장 최근 것을 고른다.
# 예전 빌드는 앱 jar 옆에 런처 jar(rag-agent-X.Y.Z-launcher.jar)도 만들었다 — 지금은 만들지 않지만(app-launcher 로 옮겼다)
# target 에 남아 있으면 앱으로 띄우지 않게 계속 뺀다.
if [ -n "$BUILD_MODE" ]; then
  if [ ! -f target/maven-archiver/pom.properties ]; then
    echo "오류: 빌드한 JAR 의 버전 정보를 찾을 수 없습니다." >&2
    exit 1
  fi
  VERSION=$(sed -n 's/^version=//p' target/maven-archiver/pom.properties)
  JAR_PATH="target/rag-agent-$VERSION.jar"
  if [ -z "$VERSION" ] || [ ! -f "$JAR_PATH" ]; then
    echo "오류: 빌드한 JAR 을 찾을 수 없습니다: $JAR_PATH" >&2
    exit 1
  fi
else
  JAR_PATH=$(ls -t target/rag-agent-*.jar 2>/dev/null | grep -v -- '-launcher\.jar$' | head -1 || true)
fi

# .cmd 와 같은 자리(run/rag-agent.jar)를 쓴다 — 아래 복사 대상이자 실행 대상.
RUN_DIR="run"
RUN_JAR="$RUN_DIR/rag-agent.jar"
SKIP_COPY=""

if [ -z "$JAR_PATH" ]; then
  if [ -f "$RUN_JAR" ]; then
    # 빌드 산출물은 없지만 예전에 복사해 둔 것이 있다 — mvn clean 후 재빌드 없이 다시 띄우는 경우다.
    # 없는 파일을 복사하려다 죽는 것보다 있는 것으로 도는 편이 낫고, 대신 최신이 아님을 알린다.
    echo ""
    echo "알림: target/rag-agent-*.jar 파일이 없습니다."
    echo "      이미 있는 $RUN_JAR 로 진행합니다 (복사하지 않음)."
    echo "      최신 빌드로 실행하려면 중단 후 sh ./mvnw clean package -DskipTests 를 먼저 실행하세요."
    echo ""
    sleep 3
    SKIP_COPY=1
  else
    echo "오류: target/rag-agent-*.jar 도 $RUN_JAR 도 없습니다. 먼저 빌드하세요:"
    echo "      sh ./mvnw clean package -DskipTests"
    exit 1
  fi
fi

if [ -n "$JAR_PATH" ]; then
  echo "JAR_NAME=$(basename "$JAR_PATH")"
else
  echo "JAR_NAME=$(basename "$RUN_JAR") (기존)"
fi

# Docker 를 쓰지 않는 스크립트이므로 chroma 백엔드면 Chroma 서버가 이미 떠 있어야 한다.
# 정하지 않으면 sqlite-vec 이거나 첫 실행 마법사·설정 화면에서 정한 것이다 — 경고하지 않는다.
case "${VECTORSTORE_TYPE:-sqlite-vec}" in
  sqlite-vec) ;;
  *)
    echo "경고: VECTORSTORE_TYPE=${VECTORSTORE_TYPE:-sqlite-vec} 입니다 — 이 스크립트는 Chroma 를 띄우지 않습니다."
    echo "      ${CHROMA_HOST:-http://localhost}:${CHROMA_PORT:-8001} 에 Chroma 가 이미 실행 중이어야 합니다."
    echo "      외부 의존 없이 돌리려면 .env 에 VECTORSTORE_TYPE=sqlite-vec 를 설정하세요."
    ;;
esac

# .cmd 와 동일하게 버전 없는 고정 경로(run/rag-agent.jar)로 복사한 뒤 그것을 실행한다.
# 이유 두 가지: (1) 실행 중에도 target/ 을 지우고 다시 빌드할 수 있다 — 실행 파일과 빌드
# 산출물이 분리되므로 mvn clean 이 돌아가는 앱을 건드리지 않는다. (2) 버전이 올라가도
# 실행 명령·서비스 등록·로그 경로가 그대로다.
# 참고: run/ 은 .gitignore 대상이고 데이터와 무관하다 — 실행할 JAR 만 둔다(예전에는 data/ 에 두어 데이터를 백업하면 함께 딸려 갔다).
# RUN_DIR/RUN_JAR 는 위에서(빌드 산출물 탐색 직후) 이미 정해 뒀다 — 폴백이 그 값을 봐야 하기 때문.
if [ -z "$SKIP_COPY" ]; then
  mkdir -p "$RUN_DIR"
  cp "$JAR_PATH" "$RUN_JAR"
fi

echo "======================================================="
echo "Starting... $(basename "$RUN_JAR")  port: $SERVER_PORT"
echo "======================================================="

# 감독 실행 — 앱이 종료 코드 3 으로 끝나면(설정 화면·첫 실행 마법사의 [다시 시작]) 다시 띄운다. 그 밖의 종료 코드면 끝낸다.
# RAG_AGENT_SUPERVISED=1 이 앱에게 "다시 띄워 줄 사람이 있다"고 알린다(FIRST_RUN_SETUP_DESIGN §5.4).
RAG_AGENT_SUPERVISED=1
export RAG_AGENT_SUPERVISED
set +e
while :; do
  java -jar "$RUN_JAR"
  EXIT_CODE=$?
  [ "$EXIT_CODE" -eq 3 ] || break
  echo "======================================================="
  echo "다시 시작합니다(종료 코드 3)..."
  echo "======================================================="
done
set -e
# target/ 의 JAR 을 복사 없이 그대로 실행하려면 위 루프의 java 줄 대신 아래를 사용하세요.
# java -jar "$JAR_PATH"
# Exploded(계층 추출) 실행을 쓰려면 아래를 사용하세요.
# java -jar "target/extracted/$(basename "$JAR_PATH")"
# run.log 파일에 로그를 남기고 싶다면 아래를 사용하세요.
# java -jar "$RUN_JAR" >> run.log 2>&1

echo "======================================================="
echo "Done. (exit code $EXIT_CODE)"
echo "======================================================="
exit "$EXIT_CODE"
