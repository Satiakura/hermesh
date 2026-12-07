//go:build !unix && !windows

package mobile

import "os"

func openHerSkillArchiveRead(*os.Root, string) (*os.File, error) {
	return nil, errMobileHerSkillArchiveStage
}

func onlyHerSkillArchiveLink(*os.File, os.FileInfo) bool { return false }
