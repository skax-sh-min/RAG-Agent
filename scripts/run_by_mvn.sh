#!/bin/sh
set -e

# windows_run_by_mvn_cmd_no_docker.cmd 의 macOS 판.
# Docker 없이 .env 를 로드해 소스에서 바로 Spring Boot 를 띄운다.

# scripts 폴더에서 실행된 경우 프로젝트 루트로 이동
if [ "$(basename "$(pwd)")" = "scripts" ]; then
  cd ..
fi

echo "======================================================="
echo "현재 경로: $(pwd)"

ENV_FILE=".env"

if [ ! -f "$ENV_FILE" ]; then
  # .env 가 없으면 조용히 끝나지 않고 원인을 알리며 실패한다(예전 .bat 은 아무것도 하지 않고 끝나 원인을 알기 어려웠다).
  echo "오류: $ENV_FILE 파일이 없습니다. 'cp .env.example .env' 후 값을 채우고 다시 실행하세요."
  exit 1
fi

echo ".env 환경변수를 로딩합니다..."
set -a; . "./$ENV_FILE"; set +a

# .cmd 와 동일하게 .env 값을 덮어써서 8081 로 띄운다(다른 포트를 쓰려면 이 줄을 수정).
SERVER_PORT=8081
export SERVER_PORT

# Docker 를 쓰지 않는 스크립트이므로 chroma 백엔드면 Chroma 서버가 이미 떠 있어야 한다.
case "${VECTORSTORE_TYPE:-chroma}" in
  sqlite-vec) ;;
  *)
    echo "경고: VECTORSTORE_TYPE=${VECTORSTORE_TYPE:-chroma} 입니다 — 이 스크립트는 Chroma 를 띄우지 않습니다."
    echo "      ${CHROMA_HOST:-http://localhost}:${CHROMA_PORT:-8001} 에 Chroma 가 이미 실행 중이어야 합니다."
    echo "      외부 의존 없이 돌리려면 .env 에 VECTORSTORE_TYPE=sqlite-vec 를 설정하세요."
    ;;
esac

echo "======================================================="
echo "Starting... port: $SERVER_PORT"
echo "======================================================="

# 프로젝트의 Maven Wrapper 로 실행한다 — Maven 버전이 .mvn/wrapper/maven-wrapper.properties 에 고정돼 PC 마다 같다
# (Maven 을 따로 설치할 필요도 없다). git 이 mvnw 를 실행 권한 없이 들고 있어 ./mvnw 대신 sh 로 부른다.
sh ./mvnw spring-boot:run
# run.log 파일에 로그를 남기고 싶다면 위 줄 대신 아래를 사용하세요.
# sh ./mvnw spring-boot:run >> run.log 2>&1

echo "======================================================="
echo "Done."
echo "======================================================="
