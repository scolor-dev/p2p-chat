# turn（TURN サーバー）

場所: `services/turn/`（coturn の設定と起動方法）

## 概要
P2P で直接つながれない端末同士（別の回線、NAT やファイアウォールの内側）の通信を中継する。#77。
中継するのは端末間で暗号化済みのデータだけなので、このサーバーからチャット本文は読めない。保存もしない。

## 責務
| やること | やらないこと |
|---|---|
| 直接つながらない端末の間で、パケットを中継する | 端末の認証（トークン）、認証情報の発行（signaling サーバーが行う） |
| 一時認証情報（TURN REST API 方式）の検証。期限切れの拒否 | チャット本文の保存、復号 |
| 同時割り当て数と帯域の上限 | |

## 仕組み
1. 端末が signaling サーバーの `GET /ice-servers` を呼ぶ（Bearer トークンで認証）
2. signaling サーバーが、共有秘密で一時認証情報を作って返す
   - `username = <期限の UNIX 秒>:<deviceId>`
   - `credential = base64(HMAC-SHA1(秘密, username))`
3. 端末はその認証情報で coturn に中継を頼む。coturn は同じ秘密で検証する（`use-auth-secret`）
4. 期限が近づくと、端末は認証情報を取り直して ICE 再起動し、接続を保ったまま新しい中継に切り替える

## 起動（Linux。例: Ubuntu / Debian）
coturn は Linux で動かす。LAN で試すときも、端末から届く Linux マシンで起動する。

```sh
sudo apt install coturn
sudo cp services/turn/turnserver.conf /etc/turnserver.conf
sudo editor /etc/turnserver.conf     # static-auth-secret と（必要なら）external-ip を埋める
sudo chmod 600 /etc/turnserver.conf  # 秘密を含むので、root だけが読めるようにする
# Debian / Ubuntu のパッケージは既定で止まっているので、有効にする
sudo sed -i 's/^#\?TURNSERVER_ENABLED=.*/TURNSERVER_ENABLED=1/' /etc/default/coturn
sudo systemctl enable --now coturn
sudo journalctl -u coturn -f         # ログ
```

- `static-auth-secret` は長いランダムな文字列にする（例: `openssl rand -hex 32`）。埋めたファイルはリポジトリにコミットしない。
- `external-ip` は、NAT の内側（クラウドの VPS など）で動かすときに、端末から届く IP を書く。LAN の中で直接届くなら不要。

### 開けるポート
| ポート | 用途 |
|---|---|
| 3478/udp、3478/tcp | TURN の待ち受け |
| 49160–49200/udp | 中継（`turnserver.conf` の `min-port`〜`max-port`） |
| 5349/tcp | TURNS（TLS を有効にしたとき） |

## signaling サーバーとの合わせ方
signaling サーバーを、同じ秘密と、端末から届く URL で起動する（`<TURN の IP>` は coturn を動かしているマシンの IP）。

```sh
cd services/signaling
TURN_URLS="turn:<TURN の IP>:3478?transport=udp,turn:<TURN の IP>:3478?transport=tcp" \
TURN_SECRET="<static-auth-secret と同じ値>" \
go run ./cmd/signaling
```

起動ログに `TURN enabled` が出れば有効。`TURN_URLS` と `TURN_SECRET` のどちらかが空なら TURN は無効で、
アプリはこれまでどおり STUN だけで動く。

## 動作の確認
- アプリを `./gradlew installDebug -PforceTurnRelay=true` で入れると、中継だけを使う（同じ Wi-Fi でも TURN を通る）。
  これでチャットできれば、TURN が使えている。
- `journalctl -u coturn` に、割り当て（`ALLOCATE`）のログが出る。
- 確認項目は `docs/test/mvp-check.md` の「項目 10: TURN（#77）」を参照。

## 公開するときの注意
- TURNS（TLS）を有効にし、アプリの `TURN_URLS` に `turns:` を使う。signaling も `https://` と `wss://` に移行する。
- `turnserver.conf` の `denied-peer-ip`（プライベート帯）を有効にして、内部ネットワークへの中継を防ぐ。
- `total-quota`、`user-quota`、`max-bps` を、想定する同時接続数と帯域に合わせて見直す。
