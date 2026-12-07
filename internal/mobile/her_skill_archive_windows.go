package mobile

import (
	"os"

	"golang.org/x/sys/windows"
)

func openHerSkillArchiveRead(root *os.Root, name string) (*os.File, error) {
	return root.Open(name)
}

func onlyHerSkillArchiveLink(file *os.File, _ os.FileInfo) bool {
	var stat windows.ByHandleFileInformation
	return windows.GetFileInformationByHandle(windows.Handle(file.Fd()), &stat) == nil && stat.NumberOfLinks == 1
}
