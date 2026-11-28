# 🍪 Snac

남는 통신 데이터를 안전결제(에스크로)로 사고파는 거래 플랫폼

![Snac](https://github.com/user-attachments/assets/78461da4-dee7-4be4-882e-df732ee39129)

## 시연 영상

[![Snac 시연 영상](https://img.youtube.com/vi/TuABjUV7xGg/maxresdefault.jpg)](https://youtu.be/TuABjUV7xGg)

## 서비스 설명

> 남는 통신 데이터를 쉽고 안전하게 사고파는 실시간 데이터 거래 플랫폼, Snac

- **실시간 거래**: 판매자와 구매자가 바로 연결되어, 남는 데이터를 빠르고 쉽게 거래할 수 있습니다.
- **안전결제**: 구매 대금을 플랫폼이 맡아 두었다가 거래가 끝나면 판매자에게 정산합니다. 판매자가 데이터를 보내지 않거나 거래가 취소되면 구매자에게 돌려줍니다.
- **익명성**: 개인정보를 드러내지 않고 거래할 수 있도록 익명 매칭을 제공합니다.

## 주요 기능

### 홈 화면

![홈 화면](https://github.com/user-attachments/assets/9ef81647-4677-4267-9436-361011f8dc25)

### 구매글 · 판매글

![구매글 판매글](https://github.com/user-attachments/assets/1a02a759-205d-497f-9db5-323c9b686453)

### 구매글 · 판매글 거래

![구매글 판매글 거래](https://github.com/user-attachments/assets/718a5c2f-fb5f-414f-9151-6b9b2a6580c6)

### 실시간 매칭

![실시간 매칭 1](https://github.com/user-attachments/assets/c9b43660-a638-45a2-9efd-88696b34515e)

![실시간 매칭 2](https://github.com/user-attachments/assets/42dfce22-349a-4c7e-a6d6-96a1da17b147)

### 거래 내역

![거래 내역](https://github.com/user-attachments/assets/8bfb3c24-d595-4cb8-913c-9b0aede3f632)

## 시스템 아키텍처

![Snac 시스템 아키텍처](https://github.com/user-attachments/assets/ff832644-a3dc-481d-b0c9-a0537b5dc687)

## 디렉토리 구조

```
com.ureca.snac
├── asset          # 자산 내역 (머니 / 포인트)
├── auth           # 인증 · 인가 (로그인, 회원가입, 소셜 연동)
├── board          # 구매글 · 판매글
├── common         # 공통 예외, 응답 구조, 커서 페이징, Slack 알림
├── config         # 전역 설정 (RabbitMQ, QueryDSL, 비동기 등)
├── dev            # 개발용 단축 API
├── favorite       # 단골
├── finance        # 계좌, 은행
├── infra          # 토스페이먼츠 API 연동
├── loadtest       # 부하 테스트 · 장애 주입
├── member         # 회원
├── money          # 머니 충전 요청 (주문서)
├── mypage         # 마이페이지
├── notification   # 알림 (WebSocket, RabbitMQ)
├── outbox         # Transactional Outbox (이벤트 발행 보장)
├── payment        # 결제 승인 · 취소 · 복구
├── settlement     # 정산
├── swagger        # API 문서
├── trade          # 거래 (에스크로)
└── wallet         # 지갑, 잔액
```

## Tech Stack

**프론트엔드**

![FE](https://github.com/user-attachments/assets/ad05aaf0-2288-4dc1-827c-2e7a77ffc5ab)

**백엔드**

![BE](https://github.com/user-attachments/assets/21e6a9fb-7fe4-4bbb-9bcd-3ff51b621c40)

**인프라**

![Infra](https://github.com/user-attachments/assets/c2f28915-222a-4fef-91ad-4f4fa29275f5)

## 팀원

**프론트엔드**

| <img src="https://avatars.githubusercontent.com/u/196058650?v=4" width="120" alt="김현훈"/> | <img src="https://avatars.githubusercontent.com/u/97035336?v=4" width="120" alt="양세현"/> | <img src="https://avatars.githubusercontent.com/u/51819005?v=4" width="120" alt="이승우"/> |
| :---: | :---: | :---: |
| **[김현훈](https://github.com/hyonun321)** | **[양세현](https://github.com/yshls)** | **[이승우](https://github.com/seungwoo505)** |

**백엔드**

| <img src="https://avatars.githubusercontent.com/u/116072376?v=4" width="120" alt="이재윤"/> | <img src="https://avatars.githubusercontent.com/u/144317474?v=4" width="120" alt="정동현"/> | <img src="https://avatars.githubusercontent.com/u/121170730?v=4" width="120" alt="정유민"/> | <img src="https://avatars.githubusercontent.com/u/45346977?v=4" width="120" alt="홍석준"/> |
| :---: | :---: | :---: | :---: |
| **[이재윤](https://github.com/iju42829)** | **[정동현](https://github.com/mookkae)** | **[정유민](https://github.com/mike7643)** | **[홍석준](https://github.com/seokjuun)** |
