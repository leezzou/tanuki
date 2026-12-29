// 单请求进程。标准输入首行仅为宿主生成的元信息，正文不进参数、日志或临时文件。
package main

import (
	"bufio"
	"encoding/json"
	"fmt"
	"github.com/yetone/magpie/internal/gateway"
	"io"
	"os"
)

func run(in io.Reader, out io.Writer) (ok bool) {
	defer func() {
		if recover() != nil {
			ok = false
		}
	}()
	r := bufio.NewReaderSize(in, 4096)
	header, err := r.ReadSlice('\n')
	if err != nil || len(header) > 2048 {
		return false
	}
	var frame gateway.DouyaFrame
	if json.Unmarshal(header, &frame) != nil {
		return false
	}
	body, err := io.ReadAll(io.LimitReader(r, gateway.DouyaLimit+1))
	if err != nil {
		return false
	}
	name, stream, wire, err := gateway.DouyaPrepare(frame, body)
	if err == gateway.ErrDouyaOutputCap {
		// 只回传固定状态。旧版宿主也会把此行视作无效帧，绝不拿它发出上游请求。
		fmt.Fprintln(out, "output_cap_conflict")
		return false
	}
	if err != nil {
		return false
	}
	if _, err = fmt.Fprintf(out, "%s %t %d\n", name, stream, len(wire)); err != nil {
		return false
	}
	n, err := out.Write(wire)
	return err == nil && n == len(wire)
}

func main() {
	if !run(os.Stdin, os.Stdout) {
		os.Exit(65)
	}
}
