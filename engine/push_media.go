package airplay

import (
	"context"
	"io"
	"time"
)

// Sorgenti "push": Android cattura e codifica, il motore riceve frame H.264 e PCM già pronti
// invece di avviare GStreamer. Questo file viene copiato in internal/airplay da engine/prepare.sh.

type PushEncoder interface {
	SetBitrateKbps(kbps int)
	RequestKeyFrame()
}

type pushRuntime struct{ enc PushEncoder }

func (r pushRuntime) setBitrateKbps(kbps int) error { r.enc.SetBitrateKbps(kbps); return nil }
func (r pushRuntime) setFrameRate(int) error        { return nil } // il ritmo lo dà lo schermo
func (r pushRuntime) requestKeyFrame() error        { r.enc.RequestKeyFrame(); return nil }
func (r pushRuntime) stop()                         {}

type PushVideo struct {
	units  chan VideoAccessUnit
	ctx    context.Context
	cancel context.CancelFunc
}

func (p *PushVideo) Read([]byte) (int, error) { return 0, io.EOF }
func (p *PushVideo) Close() error             { p.cancel(); return nil }

func (p *PushVideo) ReadVideoAccessUnit() (VideoAccessUnit, error) {
	select {
	case u := <-p.units:
		return u, nil
	case <-p.ctx.Done():
		return VideoAccessUnit{}, io.EOF
	}
}

// Push blocca se la rete è lenta, così è l'encoder a scartare i frame; false = flusso chiuso.
func (p *PushVideo) Push(annexB []byte, pts time.Time) bool {
	select {
	case p.units <- VideoAccessUnit{AnnexB: annexB, PTS: pts}:
		return true
	case <-p.ctx.Done():
		return false
	}
}

func NewPushVideo(ctx context.Context, enc PushEncoder, width, height, fps, maxKbps int) (*ScreenCapture, *PushVideo) {
	ctx, cancel := context.WithCancel(ctx)
	p := &PushVideo{units: make(chan VideoAccessUnit, 1), ctx: ctx, cancel: cancel}
	rt := pushRuntime{enc}
	return &ScreenCapture{
		stdout: p, frames: p, cancel: cancel, runtime: rt, streamOnly: true,
		rate:   newVideoRateController(rt, maxKbps, fps, nil),
		format: CaptureFormat{Width: width, Height: height, FPS: fps},
	}, p
}

func NewPushAudio(codec AudioCodec) (*AudioCapture, *io.PipeWriter) {
	r, w := io.Pipe()
	return &AudioCapture{pcmPipe: r, codec: codec, waitCh: make(chan struct{})}, w
}

// ForceNTP salta la sincronizzazione PTP: le TV Samsung, LG e simili con AirTunes 377.40 la dichiarano,
// non la forniscono e poi riavviano il loro servizio AirPlay (oltre 30 s di attesa).
func (c *AirPlayClient) ForceNTP() { c.ntpFallback = true }
