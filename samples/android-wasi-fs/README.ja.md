# Android WASI 0.3 ファイルシステム検証アプリ

> [English](README.md)

`samples/android-wasi-fs` は、Android 実機およびエミュレータ上で `wasi:filesystem@0.3.0` のホスト統合を検証する composite build サンプルです。既定の AOT バックエンドと `addWasiDependency` を有効にした構成で、アプリ内部で実装した各種カスタム `Descriptor` の挙動を確認します。

## 対象とする検証領域

この検証アプリは、Android の 3 系統のストレージ領域を WASI の事前オープンマウントとして公開します。

* アプリ専用およびメディア直結の実ファイルシステム領域
* URI およびプロバイダベースのカスタム `Descriptor` 領域
* アプリ同梱リソースおよび仮想ファイルシステム領域

実ファイルシステム領域では、内部ストレージの `filesDir`、`cacheDir`、`noBackupFilesDir`、`codeCacheDir` に加え、外部ストレージの `getExternalFilesDir`、`externalCacheDir`、`externalMediaDirs`、`nativeLibraryDir`、および MediaStore の直接ファイルパスを `WasiPathDescriptor` でマウントします。

URI およびプロバイダ領域では、Photo Picker、Storage Access Framework のドキュメントとディレクトリツリー、`MediaStore` コレクション、およびテスト用 `FileProvider` をカスタム `Descriptor` でマウントします。アプリ同梱および仮想領域では、`AssetManager` の非圧縮および圧縮アセット、`res/raw`、ZIP アーカイブ、およびインメモリ仮想ファイルシステムを検証します。

## WASI ゲストコンポーネントのビルド

検証ロジックは `guest` ディレクトリ配下の Rust クレートに実装しています。`runtime-wasi/wit` を正本参照して `wit-bindgen` によりバインディングを生成し、ビルド済みバイナリを `app/src/main/wasm/wasi-fs-probe.wasm` へ配置しています。

```bash
samples/android-wasi-fs/build-wasm.sh
```

ゲストのソースや `guest/wit/world.wit` を変更した場合は、上記のビルドスクリプトを実行して Wasm バイナリを再生成してください。

## ビルドおよび自動テストの実行

ホスト JVM のユニットテスト、R8 縮小を有効にしたリリース APK ビルド、およびエミュレータ上の instrumented test はリポジトリルートから次のコマンドで実行します。

```bash
./gradlew -p samples/android-wasi-fs :app:testDebugUnitTest :app:assembleRelease :app:assembleDebugAndroidTest
./gradlew -p samples/android-wasi-fs :app:connectedAndroidTest
```

ホスト JVM テストでは、インメモリ、ZIP アーカイブ、URI コレクション、SAF ドキュメントツリー、および MediaStore コレクションの各 `Descriptor` の境界条件とエラーコード変換を検証します。さらに AOT コンパイル済みゲストをホスト JVM 上で実行し、`wasi03Imports` と生成済み `imports` の `base` オーバーロードの結合を確認します。

`connectedAndroidTest` では、対話ダイアログを伴わない決定論的な統合項目を API 34 エミュレータ上の ART で検証します。事前ゲートモードでの未許可領域の除外、強制マウントモードでの `ErrorCode.Access` および `ErrorCode.NotPermitted` への変換、非圧縮および圧縮アセットのシーク挙動の違い、自己発行 `FileProvider` URI のインテント権限フラグに基づく読み書き、および `MediaStore.Downloads` への `IS_PENDING` 書き込みと `IS_PENDING = 0` 確定を自動検査します。なお同一アプリ内の `FileProvider` は OS 側で自 UID へのアクセスを許可するため、OS レベルのクロスアプリ URI 権限剥奪を確かめる場合は別アプリから共有されたコンテンツ URI を用います。

## システム UI 依存フローの手動検証チェックリスト

システムピッカーや実行時パーミッションダイアログは対話 UI を伴うため、実機またはエミュレータ上で画面から次の手順を確認します。

* 実行時メディア権限の許可、拒否、および Android 14 部分アクセス許可の遷移
* Photo Picker での単一選択、複数選択、およびキャンセル時の状態反映
* SAF ドキュメントの読み取りと新規作成およびキャンセル
* SAF ディレクトリツリーの選択、ファイル作成、リネーム、削除、および永続化権限の剥奪
* 自己発行 `FileProvider` インテントの受信と一時権限の剥奪

はじめに事前ゲートモードで `Run Probe Suite` を実行し、権限未付与かつ未選択の状態で `MediaStore` 画像コレクションなどがマウント一覧に含まれないことを確認します。次に画面のスイッチで強制マウントモードへ切り替え、再度実行して `ErrorCode.Access` がアプリクラッシュや Wasm トラップなしに一覧表示されることを確認します。

続いて `Request Media Perm` を押し、Android 14 以降では「制限付きアクセスを許可」を選んで一部の写真のみ許可します。再実行すると、選択した画像のみが `/mediastore/images` で列挙されます。その後、アプリ情報画面またはダイアログで許可対象を追加または全許可へ変更し、一覧が増えることを確認します。

Photo Picker と SAF の検証では、`Photo Picker (1)`、`Photo Picker (Multi)`、`SAF OpenDoc`、`SAF CreateDoc`、`SAF Tree` を順に操作します。キャンセルした際は既存状態が壊れずステータスメッセージに反映されることを確認します。ディレクトリツリー選択後は `Run Probe Suite` で作成・リネーム・削除の成功を確認し、続けて `Revoke SAF Tree` を押してから強制マウントモードで再実行し、`ErrorCode.NotPermitted` へ変換されることを確認します。

`Self FileProvider` を押すとアプリ自身が `FLAG_GRANT_WRITE_URI_PERMISSION` 付きインテントを受け取ります。`Run Probe Suite` で読み取り専用 URI への書き込み拒否と書き込み可能 URI への読み書き成功を確認した後、`Revoke FileProvider` と `Reset All` で初期状態へ戻せることを確認します。
