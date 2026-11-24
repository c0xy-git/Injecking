# INJACKING

INJACKING은 Java 서버 코드에서 동적으로 구성된 SQL의 위험 후보를 찾는 로컬 정적 분석 도구입니다. 실행 지점, 판단 근거, 개선 방향을 CLI 또는 보고서에서 확인할 수 있습니다.

## 시작하기

JDK 17 이상이 필요합니다. 프로젝트 루트에서 실행합니다.

```sh
sh build.sh
java -jar build/injacking.jar --scan samples/vulnerable --json report.json --html report.html
```

Windows에서는 `build.bat`으로 빌드할 수 있습니다. 회귀 테스트는 `sh test.sh`, Windows에서는 `test.bat`을 실행합니다.

## 검사 범위

JDBC, Spring JDBC, JPA/Hibernate 호출과 Java 코드의 MyBatis SQL 애너테이션을 검사합니다. 제공된 샘플에서 위험 후보는 2건, 개선 샘플에서는 0건이 표시됩니다. 보고서 이름으로는 새 파일을 지정하세요. 분석 결과를 검토할 때는 실제 입력이 쿼리에 전달되는 경로를 확인합니다.

[CLI·Java API와 보고서 명세](docs/API.md)
