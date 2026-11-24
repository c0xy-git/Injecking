# INJACKING

INJACKING은 Java 서버 코드의 SQL Injection 위험을 검토하기 위한 로컬 정적 분석 도구입니다. 현재 소스는 프로젝트 탐색, Java AST 파싱, 변수와 메서드 반환값의 추적 기반을 제공합니다. CLI에서 파일 수집과 구문 분석 알림을 확인할 수 있습니다.

## 시작하기

JDK 17 이상이 필요합니다. 프로젝트 루트에서 실행합니다.

```sh
sh build.sh
java -jar build/injacking.jar --scan samples/vulnerable
```

Windows에서는 `build.bat`으로 빌드할 수 있습니다. 회귀 테스트는 `sh test.sh`, Windows에서는 `test.bat`을 실행합니다.

`--scan`은 Java 파일 하나나 폴더를 받습니다. 검사 알림이 없는 경우 종료 코드 0, 잘못된 경로나 불완전한 분석은 2로 표시합니다.
