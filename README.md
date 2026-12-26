# Neeko (니코)

스마트폰과 태블릿을 Windows PC의 **무선 보조 모니터**로 쓰는 오픈소스 앱입니다. 공유기가 없는 곳에서도 PC와 폰을 직접 연결해 쓰는 것이 목표입니다.

> Neeko aims to turn Android phones and tablets into a wireless second monitor for Windows PCs, even without a router. It is at an early experimental stage and cannot display a PC screen yet.

## 지금 어디까지 되었나

**아직 PC 화면을 보여 주지 못합니다.** 두 기기를 공유기 없이 직접 연결할 수 있는지, 화면을 보낼 만큼 빠른지 확인하는 단계입니다.

지금 쓸 수 있는 것은 [Wi-Fi Direct 시험 앱](wifi-direct-probe/README.md)입니다. 폰과 PC를 직접 연결하고 속도, 유실, 도착 시간을 잽니다. 갤럭시 Z 폴드8과 노트북 한 대로 실내에서 쟀을 때, 노트북이 공유기에 연결돼 있을 때와 연결돼 있지 않을 때 모두 화면을 보낼 만한 속도가 나왔습니다. 공유기에 연결돼 있으면 노트북의 인터넷도 유지됐습니다.

## 만들려는 것

- 공유기 없이 연결합니다. 같은 공유기나 폰의 핫스팟으로도 연결할 수 있게 합니다.
- 갤럭시 Z 폴드8을 먼저 지원하고, 다른 안드로이드 폰과 태블릿으로 넓힙니다.
- 접고 펴거나 돌리면 PC의 보조 모니터 크기도 함께 바뀝니다.
- 폰 화면을 터치하면 PC에 입력됩니다.
- 처음 연결할 때 상대 기기를 확인하고, 화면과 입력을 암호화합니다.

아이폰은 안드로이드 앱이 쓸 만해진 뒤에 검토합니다.

## 라이선스

[Apache License 2.0](LICENSE)

이 프로젝트는 Riot Games와 관련이 없으며 Riot Games가 승인하거나 후원하지 않습니다. This project is not affiliated with, endorsed, or sponsored by Riot Games.
