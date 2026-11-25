# INJACKING

## 커밋 가이드

### 커밋 메시지 컨벤션

권장 형식은 `타입(범위): 변경 내용`입니다. 범위는 생략할 수 있으며, 제목에는 무엇을 바꿨는지 짧고 구체적으로 적습니다.

| 타입 | 용도 | 예시 |
| --- | --- | --- |
| `feat` | 기능 추가 | `feat(analysis): MyBatis 분석 규칙 추가` |
| `fix` | 오류 수정 | `fix(report): HTML 특수문자 이스케이프 수정` |
| `docs` | 문서 변경 | `docs: 커밋 가이드 추가` |
| `refactor` | 동작을 유지하는 구조 개선 | `refactor(ui): 결과 표시 로직 분리` |
| `test` | 테스트 추가·수정 | `test(analysis): SQL 탐지 회귀 사례 추가` |
| `chore` | 설정·관리 작업 | `chore: 빌드 산출물 제외 설정 추가` |

하나의 커밋에는 하나의 목적을 담고, `수정`, `작업 완료`처럼 내용이 드러나지 않는 제목은 피합니다. 복잡한 변경은 본문에 이유와 검증 결과를 덧붙입니다.

### 주의사항

- 커밋 전 `git diff --cached`로 실제 포함될 내용을 확인하고, 코드 변경 시 `./test.sh` 또는 `test.bat`가 통과하는지 확인합니다.
- `.gitignore`에서 제외하는 `build/`, `target/`, `out/`, `*.class`, `reports/` 등은 강제로 추가하지 않습니다.
- 비밀번호, 토큰, 개인 설정, 실제 서비스의 소스·보고서 등 민감한 자료를 커밋하지 않습니다.
- 잘못 스테이징한 파일은 `git restore --staged "파일 경로"`로 제외할 수 있습니다. 작업 파일은 유지됩니다. 최초 커밋 전에는 대신 `git rm --cached -- "파일 경로"`를 사용합니다.
- `pull`이나 `push`가 이력 차이로 실패하면 원인을 확인하고 팀의 병합 방식에 따라 해결합니다. 충돌 표시를 제거한 뒤 다시 검증하고 커밋하세요.
- 공유 브랜치에서 `git push --force`, `git reset --hard` 등 이력이나 작업 내용을 잃을 수 있는 명령은 신중히 사용합니다.

## 서비스 소개

INJACKING은 Java와 MyBatis XML의 SQL Injection 위험 후보를 찾고, Swing 화면과 HTML 보고서에서 원본 코드와 수정 예시를 비교하는 로컬 정적 분석 도구입니다.

## 시작하기

JDK 17 이상이 필요합니다. 프로젝트 루트에서 실행합니다.

```sh
sh build.sh
java -jar build/injacking.jar --scan samples/vulnerable --json report.json --html report.html
java -jar build/injacking.jar --demo
```

Windows에서는 `build.bat`으로 빌드할 수 있습니다. 회귀 테스트는 `sh test.sh`, Windows에서는 `test.bat`을 실행합니다.

## 검사 범위

JDBC, Spring JDBC, JPA/Hibernate 호출과 Java 코드의 MyBatis SQL 애너테이션을 검사합니다. MyBatis XML 매퍼의 직접 치환도 검사합니다. 제공된 샘플에서 위험 후보는 5건, 개선 샘플에서는 0건이 표시됩니다. 보고서 이름으로는 새 파일을 지정하세요. 분석 결과를 검토할 때는 실제 입력이 쿼리에 전달되는 경로를 확인합니다.

[CLI·Java API와 보고서 명세](docs/API.md)
