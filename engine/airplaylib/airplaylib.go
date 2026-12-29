// Package airplaylib espone ad Android (via gomobile) il mittente AirPlay 2 di doubletake.
// Ispirato a https://github.com/jqssun/android-display-mirror (GPL-3.0).
package airplaylib

import (
	"context"
	"errors"
	"fmt"
	"io"
	"log"
	"regexp"
	"strings"
	"sync"
	"time"

	"doubletake/internal/airplay"
)

// EventHandler riceve gli eventi di una Session. OnClosed arriva una sola volta.
type EventHandler interface {
	OnConnected(audio bool)
	OnPin()
	OnClosed(reason string)
	OnLog(line string)
	// richieste all'encoder, in base alla qualità del Wi-Fi
	SetBitrateKbps(kbps int)
	RequestKeyFrame()
}

const (
	FPS            = 60
	MaxBitrateKbps = 16000
)

type Session struct {
	handler EventHandler
	ctx     context.Context
	cancel  context.CancelFunc
	pin     chan string
	closed  sync.Once

	mu     sync.Mutex
	client *airplay.AirPlayClient
	mirror *airplay.MirrorSession
	video  *airplay.PushVideo
	audio  *io.PipeWriter
	primed bool // true dopo il primo keyframe
}

var creds *airplay.CredentialStore

// TV che hanno rifiutato PTP da quando l'app è aperta
var noPTP sync.Map

// SetCredentialsPath: file privato dell'app con le chiavi di abbinamento (niente PIN dalla seconda volta).
func SetCredentialsPath(path string) error {
	cs, err := airplay.NewCredentialStore(path)
	if err != nil {
		return err
	}
	creds = cs
	return nil
}

func NewSession(handler EventHandler) *Session {
	ctx, cancel := context.WithCancel(context.Background())
	return &Session{handler: handler, ctx: ctx, cancel: cancel, pin: make(chan string, 1)}
}

type logWriter struct{ h EventHandler }

var (
	noise   = regexp.MustCompile(`^\[(FP|READ|ENC-[A-Z]+|RTSP|CHACHA|SEND|AUDIO-CHACHA|DATA-READ|FEEDBACK)\]`)
	secrets = regexp.MustCompile(`[0-9a-fA-F]{16,}|(\d{1,3} ){7,}\d{1,3}`)
)

// L'utente può condividere il registro: niente chiavi di sessione né dettagli dei pacchetti.
func (w logWriter) Write(p []byte) (int, error) {
	if !noise.Match(p) {
		w.h.OnLog(secrets.ReplaceAllString(strings.TrimRight(string(p), "\n"), "…"))
	}
	return len(p), nil
}

// Connect non blocca: l'esito arriva con OnConnected oppure OnClosed.
func (s *Session) Connect(host string, port int) {
	log.SetFlags(0)
	log.SetOutput(logWriter{s.handler})
	airplay.SetDebugMode(true)
	// margine per il Wi-Fi: su Android il motore non riesce a riconoscere da sé la rete senza fili
	airplay.SetTargetLatency(150 * time.Millisecond)
	go func() {
		if err := s.run(host, port); err != nil {
			s.close(err.Error())
		}
	}()
}

func (s *Session) run(host string, port int) error {
	client := airplay.NewAirPlayClient(host, port)
	s.mu.Lock()
	s.client = client
	s.mu.Unlock()
	if err := client.Connect(s.ctx); err != nil {
		return fmt.Errorf("connect: %w", err)
	}
	info, err := client.GetInfo()
	if err != nil {
		return fmt.Errorf("info: %w", err)
	}
	s.logf("TV %s (%s) AirTunes %s features=%#x flags=%#x", info.Name, info.Model, info.SourceVersion, info.Features, info.StatusFlags)
	if err := s.authenticate(client, info); err != nil {
		return err
	}
	// i ricevitori senza FairPlay usano le chiavi di pair-verify
	if client.FpEkey == nil {
		if err := client.FairPlaySetup(s.ctx); err != nil && !errors.Is(err, airplay.ErrFairPlayUnsupported) {
			return fmt.Errorf("fairplay: %w", err)
		}
	}
	if _, broken := noPTP.Load(info.DeviceID); broken || strings.HasPrefix(info.SourceVersion, "377.") {
		client.ForceNTP()
	}
	mirror, err := client.SetupMirror(s.ctx, airplay.StreamConfig{FPS: FPS, TargetWidth: 1920, TargetHeight: 1080, Bitrate: MaxBitrateKbps})
	if err != nil {
		if strings.Contains(err.Error(), "PTP timing unavailable") {
			noPTP.Store(info.DeviceID, true) // il prossimo tentativo usa NTP
		}
		return fmt.Errorf("setup: %w", err)
	}

	capture, video := airplay.NewPushVideo(s.ctx, s.handler, 1920, 1080, FPS, MaxBitrateKbps)
	defer capture.Stop() // sblocca SendFrame
	var pcm *airplay.AudioCapture
	var audio *io.PipeWriter
	if mirror.HasAudio() {
		pcm, audio = airplay.NewPushAudio(mirror.AudioCodec())
	}
	s.mu.Lock()
	if s.ctx.Err() != nil {
		s.mu.Unlock()
		mirror.Close()
		return s.ctx.Err()
	}
	s.mirror, s.video, s.audio = mirror, video, audio
	s.mu.Unlock()

	w, h := info.DisplaySize()
	s.logf("connesso: display %dx%d, audio=%v", w, h, audio != nil)
	s.handler.OnConnected(audio != nil)

	if audio != nil {
		go func() {
			err := mirror.StreamAudio(s.ctx, pcm, mirror.AudioStream())
			s.logf("audio terminato: %v", err)
			audio.CloseWithError(io.ErrClosedPipe) // sblocca SendAudio
		}()
	}
	return fmt.Errorf("stream: %w", mirror.StreamFrames(s.ctx, capture, 0))
}

// Stesse regole di doubletake: una TV già abbinata deve dimostrare di essere lei,
// oppure mostrare un nuovo PIN; mai un ripiego silenzioso senza autenticazione.
func (s *Session) authenticate(client *airplay.AirPlayClient, info *airplay.ReceiverInfo) error {
	var saved *airplay.SavedCredentials
	if creds != nil {
		saved = creds.Lookup(info.DeviceID)
	}
	if saved.HasPairingCredentials() {
		var verifyErr error
		step := airplay.AfterSavedPairing(saved, func() error {
			if verifyErr = client.RestorePairingCredentials(saved); verifyErr == nil {
				verifyErr = client.PairVerify(s.ctx)
			}
			return verifyErr
		})
		switch step {
		case airplay.SavedPairingVerified:
			return nil
		case airplay.SavedPairingRefuse:
			return fmt.Errorf("identity: %w", verifyErr)
		}
		s.logf("credenziali salvate rifiutate (%v), nuovo abbinamento", verifyErr)
		if verifyErr != nil {
			client.Close()
			if err := client.Connect(s.ctx); err != nil {
				return fmt.Errorf("reconnect: %w", err)
			}
			if _, err := client.GetInfo(); err != nil {
				return fmt.Errorf("info: %w", err)
			}
		}
		if step == airplay.SavedPairingPairWithCode {
			return s.pairWithCode(client, info, client.PairWithCode)
		}
	}

	if info.RequiredPairingCredential() != airplay.PairingCredentialNone {
		return s.pairWithCode(client, info, client.Pair)
	}
	if info.RequiresPassword() { // password fissa impostata sulla TV, chiesta dopo l'abbinamento
		code, err := s.askCode(client, false)
		if err != nil {
			return err
		}
		client.SetPassword(code)
	}
	if err := client.Pair(s.ctx, ""); err != nil {
		s.logf("abbinamento senza PIN rifiutato: %v", err)
		return s.pairWithCode(client, info, client.Pair)
	}
	return nil
}

func (s *Session) pairWithCode(client *airplay.AirPlayClient, info *airplay.ReceiverInfo, pair func(context.Context, string) error) error {
	code, err := s.askCode(client, !info.RequiresPassword())
	if err != nil {
		return err
	}
	if err := pair(s.ctx, code); err != nil {
		return fmt.Errorf("pin: %w", err)
	}
	if creds != nil {
		if err := creds.SavePairing(info.DeviceID, client.PairingID, client.PairKeys.Ed25519Public,
			client.PairKeys.Ed25519Private, client.PairingProtocol(), client.ReceiverIdentity()); err != nil {
			s.logf("credenziali non salvate: %v", err)
		}
	}
	return nil
}

func (s *Session) askCode(client *airplay.AirPlayClient, show bool) (string, error) {
	if show {
		if err := client.StartPINDisplay(); err != nil {
			s.logf("richiesta PIN: %v", err)
		}
	}
	s.handler.OnPin()
	select {
	case code := <-s.pin:
		return code, nil
	case <-s.ctx.Done():
		return "", s.ctx.Err()
	}
}

func (s *Session) SubmitPin(code string) {
	select {
	case s.pin <- code:
	default:
	}
}

// SendFrame riceve un'immagine H.264 Annex-B (SPS/PPS davanti ai keyframe) catturata ageUs microsecondi fa.
func (s *Session) SendFrame(annexB []byte, keyframe bool, ageUs int64) {
	s.mu.Lock()
	v := s.video
	if v != nil && keyframe {
		s.primed = true
	}
	ok := s.primed
	s.mu.Unlock()
	if ok {
		// gomobile riusa il buffer Java solo per la durata della chiamata
		v.Push(append([]byte(nil), annexB...), time.Now().Add(-time.Duration(ageUs)*time.Microsecond))
	}
}

// SendAudio riceve PCM S16LE stereo a 44,1 kHz.
func (s *Session) SendAudio(pcm []byte) {
	s.mu.Lock()
	w := s.audio
	s.mu.Unlock()
	if w != nil {
		w.Write(pcm)
	}
}

// Volume in dB, da -30 a 0. Errore se la TV non lo comunica.
func (s *Session) Volume() (float64, error) {
	m, err := s.live()
	if err != nil {
		return 0, err
	}
	return m.ReceiverVolume()
}

func (s *Session) SetVolume(db float64) error {
	m, err := s.live()
	if err != nil {
		return err
	}
	return m.SetReceiverVolume(min(0, max(-30, db)))
}

func (s *Session) live() (*airplay.MirrorSession, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.mirror == nil {
		return nil, errors.New("non connesso")
	}
	return s.mirror, nil
}

func (s *Session) Disconnect() { s.close("disconnesso") }

func (s *Session) close(reason string) {
	s.closed.Do(func() {
		s.cancel()
		s.mu.Lock()
		client, mirror := s.client, s.mirror
		s.mu.Unlock()
		if mirror != nil {
			mirror.Close()
		}
		if client != nil {
			client.Close()
		}
		s.handler.OnClosed(reason)
	})
}

func (s *Session) logf(format string, args ...any) { s.handler.OnLog(fmt.Sprintf(format, args...)) }
