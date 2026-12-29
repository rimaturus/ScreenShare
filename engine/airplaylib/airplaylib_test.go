package airplaylib

import (
	"context"
	"net"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"doubletake/internal/airplay"
)

type events struct {
	t         *testing.T
	connected chan bool
	pin       chan bool
	closed    chan string
	mu        sync.Mutex
	log       []string
}

func newEvents(t *testing.T) *events {
	return &events{t: t, connected: make(chan bool, 1), pin: make(chan bool, 1), closed: make(chan string, 1)}
}
func (e *events) OnConnected(audio bool) { e.connected <- audio }
func (e *events) OnPin()                 { e.pin <- true }
func (e *events) OnClosed(r string)      { e.closed <- r }
func (e *events) OnLog(l string) {
	e.mu.Lock()
	e.log = append(e.log, l)
	e.mu.Unlock()
}
func (e *events) SetBitrateKbps(int) {}
func (e *events) RequestKeyFrame()   {}

func startTV(t *testing.T, addr string, auth airplay.ReceiverAuthMode) (*airplay.ReceiverServer, int, func()) {
	cfg := airplay.ReceiverConfig{
		ListenAddress: addr, Profile: airplay.ReceiverProfileModern, Auth: auth, DeviceID: "02:11:22:33:44:55",
	}
	if auth != airplay.ReceiverAuthNone {
		cfg.Code = "1234"
	}
	tv, err := airplay.NewReceiverServer(cfg)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	go tv.Serve(ctx)
	return tv, tv.Addr().(*net.TCPAddr).Port, func() { cancel(); tv.Close() }
}

func wait[T any](t *testing.T, what string, c chan T) T {
	t.Helper()
	select {
	case v := <-c:
		return v
	case <-time.After(15 * time.Second):
		t.Fatalf("timeout: %s", what)
		panic("")
	}
}

var (
	sps   = []byte{0, 0, 0, 1, 0x67, 0x42, 0xc0, 0x1e, 0xd9, 0x00, 0xa0, 0x47, 0xfe, 0xc8}
	pps   = []byte{0, 0, 0, 1, 0x68, 0xce, 0x3c, 0x80}
	idr   = append(append(append([]byte{}, sps...), pps...), 0, 0, 0, 1, 0x65, 0x88, 0x84, 0x00)
	delta = []byte{0, 0, 0, 1, 0x41, 0x9a, 0x02, 0x00}
)

func waitStats(t *testing.T, what string, ok func() bool) {
	t.Helper()
	for end := time.Now().Add(10 * time.Second); time.Now().Before(end); time.Sleep(20 * time.Millisecond) {
		if ok() {
			return
		}
	}
	t.Fatalf("timeout: %s", what)
}

// Prima connessione con PIN, seconda senza PIN, video e audio arrivano, il frame non aspetta il successivo.
func TestPinThenReconnectWithoutPin(t *testing.T) {
	if err := SetCredentialsPath(filepath.Join(t.TempDir(), "c.json")); err != nil {
		t.Fatal(err)
	}
	tv, port, stop := startTV(t, "127.0.0.1:0", airplay.ReceiverAuthPIN)
	defer stop()

	for i := 0; i < 2; i++ {
		e := newEvents(t)
		s := NewSession(e)
		s.Connect("127.0.0.1", port)
		if i == 0 {
			wait(t, "PIN", e.pin)
			s.SubmitPin("1234")
		}
		if !wait(t, "connessione", e.connected) {
			t.Fatal("audio non negoziato")
		}
		if len(e.pin) != 0 {
			t.Fatal("PIN richiesto di nuovo")
		}
		before := tv.Stats()
		s.SendFrame(delta, false, 0) // ignorato: manca il keyframe
		s.SendFrame(idr, true, 5000)
		waitStats(t, "primo frame", func() bool { return tv.Stats().VideoPackets >= before.VideoPackets+2 })
		pcm := make([]byte, 352*4)
		waitStats(t, "audio", func() bool { s.SendAudio(pcm); return tv.Stats().AudioPackets > before.AudioPackets+5 })
		s.Disconnect()
		wait(t, "chiusura", e.closed)
		s.SendFrame(idr, true, 5000) // non deve bloccarsi
		s.SendAudio(pcm)
	}
}

func TestLogHidesKeys(t *testing.T) {
	e := newEvents(t)
	w := logWriter{e}
	w.Write([]byte("[FP] fpAesKey (raw): 00112233445566778899aabbccddeeff\n"))
	w.Write([]byte("[SETUP] cipher key:       00112233445566778899aabbccddeeff\n"))
	w.Write([]byte("[SETUP] shk: [1 2 3 4 5 6 7 8 9 255]\n"))
	want := []string{"[SETUP] cipher key:       …", "[SETUP] shk: […]"}
	if !slices.Equal(e.log, want) {
		t.Fatalf("%q", e.log)
	}
}

func TestWrongPinCloses(t *testing.T) {
	creds = nil
	_, port, stop := startTV(t, "127.0.0.1:0", airplay.ReceiverAuthPIN)
	defer stop()
	e := newEvents(t)
	s := NewSession(e)
	s.Connect("127.0.0.1", port)
	wait(t, "PIN", e.pin)
	s.SubmitPin("9999")
	if r := wait(t, "chiusura", e.closed); len(r) < 4 || r[:4] != "pin:" {
		t.Fatalf("motivo inatteso: %s", r)
	}
}

func TestTVGoesAwayAndUnreachable(t *testing.T) {
	creds = nil
	_, port, stop := startTV(t, "127.0.0.1:0", airplay.ReceiverAuthNone)
	e := newEvents(t)
	s := NewSession(e)
	s.Connect("127.0.0.1", port)
	wait(t, "connessione", e.connected)
	s.SendFrame(idr, true, 5000)
	stop()
	done := make(chan bool, 1)
	go func() {
		for len(e.closed) == 0 {
			s.SendFrame(idr, true, 5000)
			time.Sleep(10 * time.Millisecond)
		}
		done <- true
	}()
	wait(t, "perdita TV", done)

	e = newEvents(t)
	NewSession(e).Connect("127.0.0.1", port)
	wait(t, "irraggiungibile", e.closed)
}

// TV Samsung/LG: dichiara PTP ma non fornisce l'orologio. Deve collegarsi al primo tentativo, via NTP.
func TestTVWithBrokenPTP(t *testing.T) {
	creds = nil
	tv, err := airplay.NewReceiverServer(airplay.ReceiverConfig{
		ListenAddress: "127.0.0.1:0", Profile: airplay.ReceiverProfileRoku, Auth: airplay.ReceiverAuthPIN, Code: "1234",
		OmitPTPClockIdentity: true,
	})
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	defer tv.Close()
	go tv.Serve(ctx)
	e := newEvents(t)
	s := NewSession(e)
	s.Connect("127.0.0.1", tv.Addr().(*net.TCPAddr).Port)
	wait(t, "PIN", e.pin)
	s.SubmitPin("1234")
	select {
	case <-e.connected:
	case r := <-e.closed:
		t.Fatal(r)
	case <-time.After(10 * time.Second):
		t.Fatal("timeout")
	}
	s.SendFrame(idr, true, 5000)
	waitStats(t, "video", func() bool { return tv.Stats().VideoPackets >= 1 })
	if n := tv.Stats().Connections; n != 1 {
		t.Fatalf("%d connessioni invece di 1", n)
	}
	s.Disconnect()
}

func TestVolumeUntouchedAndSettable(t *testing.T) {
	creds = nil
	_, port, stop := startTV(t, "127.0.0.1:0", airplay.ReceiverAuthNone)
	defer stop()
	e := newEvents(t)
	s := NewSession(e)
	if _, err := s.Volume(); err == nil {
		t.Fatal("volume prima di collegarsi")
	}
	s.Connect("127.0.0.1", port)
	wait(t, "connessione", e.connected)
	defer s.Disconnect()
	if err := s.SetVolume(-12); err != nil {
		t.Fatal(err)
	}
	if v, err := s.Volume(); err != nil || v != -12 {
		t.Fatalf("volume %v, %v", v, err)
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	for _, l := range e.log {
		if strings.Contains(l, "applied initial receiver volume") {
			t.Fatal(l)
		}
	}
}
