// The rclone the APK bundles (buildRcloneAndroid in androidApp/build.gradle.kts): upstream's own
// main with only what the app uses, a third smaller than the full build.
package main

import (
	// The backends the setup wizard offers (RcloneCatalog in core); RcloneAndroidBackendsTest
	// fails when the two lists differ.
	_ "github.com/rclone/rclone/backend/azureblob"
	_ "github.com/rclone/rclone/backend/b2"
	_ "github.com/rclone/rclone/backend/box"
	_ "github.com/rclone/rclone/backend/drive"
	_ "github.com/rclone/rclone/backend/dropbox"
	_ "github.com/rclone/rclone/backend/ftp"
	_ "github.com/rclone/rclone/backend/hidrive"
	_ "github.com/rclone/rclone/backend/jottacloud"
	_ "github.com/rclone/rclone/backend/koofr"
	_ "github.com/rclone/rclone/backend/mega"
	_ "github.com/rclone/rclone/backend/onedrive"
	_ "github.com/rclone/rclone/backend/pcloud"
	_ "github.com/rclone/rclone/backend/protondrive"
	_ "github.com/rclone/rclone/backend/s3"
	_ "github.com/rclone/rclone/backend/seafile"
	_ "github.com/rclone/rclone/backend/sftp"
	_ "github.com/rclone/rclone/backend/smb"
	_ "github.com/rclone/rclone/backend/storj"
	_ "github.com/rclone/rclone/backend/webdav"
	_ "github.com/rclone/rclone/backend/yandex"

	// The device's side of every transfer.
	_ "github.com/rclone/rclone/backend/local"

	"github.com/rclone/rclone/cmd"
	// RcloneDaemon runs `rclone rcd`; `rclone version` identifies the engine in a bug report.
	_ "github.com/rclone/rclone/cmd/rcd"
	_ "github.com/rclone/rclone/cmd/version"
	// The remote-control calls the app makes: operations/*, and config/* with the sign-in's.
	_ "github.com/rclone/rclone/fs/config"
	_ "github.com/rclone/rclone/fs/operations"
	_ "github.com/rclone/rclone/lib/oauthutil"
)

func main() {
	cmd.Main()
}
