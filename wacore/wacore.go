// Package wacore conecta la app con WhatsApp como dispositivo vinculado (whatsmeow).
//
// REGLA DE SEGURIDAD: este paquete solo puede leer y escribir en el chat del dueño de la cuenta
// consigo mismo ("Mensajes para mí"). No existe ninguna función que reciba un destinatario:
// el destino se calcula siempre acá adentro y es el propio número. Así la app no puede, ni por
// error, escribirle a otra persona (lo que haría más probable un bloqueo de la cuenta).
//
// La API usa solo tipos simples para que gomobile pueda generar las clases Java/Kotlin.
package wacore

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	_ "github.com/mattn/go-sqlite3"
	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/store"
	"go.mau.fi/whatsmeow/store/sqlstore"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
	waLog "go.mau.fi/whatsmeow/util/log"
	"google.golang.org/protobuf/proto"
)

// Listener recibe lo que pasa. Lo implementa la app en Kotlin.
type Listener interface {
	// OnStatus: "conectado", "desconectado", "vinculado", "sesion_cerrada".
	OnStatus(status string)
	// OnMessage: un mensaje que el dueño escribió en su chat consigo mismo.
	// kind: "texto", "video", "audio", "sticker", "imagen". seconds: duración si se conoce (o 0).
	OnMessage(kind string, id string, text string, mimetype string, seconds int64)
	// OnLog: avisos internos, para el registro de la app.
	OnLog(level string, msg string)
}

// Bot es la conexión con WhatsApp.
type Bot struct {
	cli      *whatsmeow.Client
	listener Listener
	db       *sqlstore.Container

	mu       sync.Mutex
	received map[string]*waE2E.Message // mensajes recientes con media, para descargarlos
	order    []string
	sent     map[string]bool // ids que mandó la app (para no responderse a sí misma)
}

// AllowedWindow: se procesan mensajes de hasta 10 minutos atrás (por si el teléfono estuvo sin conexión).
const allowedWindow = 10 * time.Minute

// New abre (o crea) la sesión guardada en dataDir.
func New(dataDir string, listener Listener) (*Bot, error) {
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		return nil, err
	}
	store.SetOSInfo("Bot de Stickers", [3]uint32{1, 0, 0})
	dsn := "file:" + filepath.Join(dataDir, "sesion.db") + "?_foreign_keys=on&_busy_timeout=5000"
	logger := &bridgeLog{l: listener, module: "wa"}
	sqlDB, err := sql.Open("sqlite3", dsn)
	if err != nil {
		return nil, err
	}
	sqlDB.SetMaxOpenConns(1)
	db := sqlstore.NewWithDB(sqlDB, "sqlite3", logger.Sub("db"))
	if err := db.Upgrade(context.Background()); err != nil {
		return nil, fmt.Errorf("base de datos: %w", err)
	}
	device, err := db.GetFirstDevice(context.Background())
	if err != nil {
		return nil, err
	}
	b := &Bot{
		listener: listener,
		db:       db,
		received: map[string]*waE2E.Message{},
		sent:     map[string]bool{},
	}
	b.cli = whatsmeow.NewClient(device, logger.Sub("cliente"))
	b.cli.AddEventHandler(b.onEvent)
	return b, nil
}

// IsLinked dice si ya hay una cuenta vinculada.
func (b *Bot) IsLinked() bool { return b.cli.Store.ID != nil }

// OwnNumber devuelve el número vinculado (solo dígitos) o "".
func (b *Bot) OwnNumber() string {
	if b.cli.Store.ID == nil {
		return ""
	}
	return b.cli.Store.ID.User
}

// Connect conecta (si no está vinculado, queda listo para PairCode).
func (b *Bot) Connect() error {
	if b.cli.IsConnected() {
		return nil
	}
	return b.cli.Connect()
}

// IsConnected dice si la conexión está abierta.
func (b *Bot) IsConnected() bool { return b.cli.IsConnected() && b.cli.IsLoggedIn() }

// PairCode pide el código de 8 letras para vincular el número (con código de país, solo dígitos).
// WhatsApp muestra además una notificación en el teléfono para escribirlo.
func (b *Bot) PairCode(phone string) (string, error) {
	if b.IsLinked() {
		return "", errors.New("ya hay una cuenta vinculada")
	}
	if !b.cli.IsConnected() {
		if err := b.cli.Connect(); err != nil {
			return "", err
		}
	}
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	return b.cli.PairPhone(ctx, phone, true, whatsmeow.PairClientChrome, "Chrome (Linux)")
}

// Disconnect cierra la conexión (la sesión queda guardada).
func (b *Bot) Disconnect() { b.cli.Disconnect() }

// Logout desvincula la cuenta y borra la sesión.
func (b *Bot) Logout() error {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	err := b.cli.Logout(ctx)
	if err != nil && b.cli.Store.ID != nil {
		_ = b.cli.Store.Delete(ctx)
	}
	return err
}

// ---------- Destino fijo: el chat propio ----------

func (b *Bot) selfChat() (types.JID, error) {
	if b.cli.Store.ID == nil {
		return types.EmptyJID, errors.New("no hay cuenta vinculada")
	}
	return types.NewJID(b.cli.Store.ID.User, types.DefaultUserServer), nil
}

func (b *Bot) isSelfChat(chat types.JID) bool {
	if b.cli.Store.ID == nil {
		return false
	}
	c := chat.ToNonAD()
	if c.Server == types.DefaultUserServer && c.User == b.cli.Store.ID.User {
		return true
	}
	lid := b.cli.Store.LID
	return !lid.IsEmpty() && c.Server == types.HiddenUserServer && c.User == lid.User
}

func (b *Bot) send(msg *waE2E.Message) (string, error) {
	to, err := b.selfChat()
	if err != nil {
		return "", err
	}
	id := b.cli.GenerateMessageID()
	b.mu.Lock()
	b.sent[id] = true
	b.mu.Unlock()
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()
	_, err = b.cli.SendMessage(ctx, to, msg, whatsmeow.SendRequestExtra{ID: id})
	return id, err
}

// SendText escribe un mensaje en el chat propio.
func (b *Bot) SendText(text string) error {
	_, err := b.send(&waE2E.Message{Conversation: proto.String(text)})
	return err
}

// SendSoundSticker manda al chat propio un sticker con sonido.
// webpPath: sticker 512x512; oggPath: audio Ogg/Opus; waveform: 64 valores 0-100.
// description: descripción del sticker (la que leen los lectores de pantalla); vacía = sin descripción.
func (b *Bot) SendSoundSticker(webpPath string, oggPath string, seconds int64, waveform []byte, animated bool, description string) error {
	if !b.IsConnected() {
		return errors.New("no hay conexión con WhatsApp")
	}
	webp, err := os.ReadFile(webpPath)
	if err != nil {
		return err
	}
	ogg, err := os.ReadFile(oggPath)
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 120*time.Second)
	defer cancel()
	au, err := b.cli.Upload(ctx, ogg, whatsmeow.MediaAudio)
	if err != nil {
		return fmt.Errorf("subiendo el audio: %w", err)
	}
	st, err := b.cli.Upload(ctx, webp, whatsmeow.MediaImage)
	if err != nil {
		return fmt.Errorf("subiendo el sticker: %w", err)
	}
	if seconds < 1 {
		seconds = 1
	}
	var label *string
	if d := strings.TrimSpace(description); d != "" {
		label = proto.String(d)
	}
	now := time.Now().Unix()
	msg := &waE2E.Message{StickerMessage: &waE2E.StickerMessage{
		URL:                proto.String(st.URL),
		DirectPath:         proto.String(st.DirectPath),
		MediaKey:           st.MediaKey,
		FileEncSHA256:      st.FileEncSHA256,
		FileSHA256:         st.FileSHA256,
		FileLength:         proto.Uint64(st.FileLength),
		Mimetype:           proto.String("image/webp"),
		Width:              proto.Uint32(512),
		Height:             proto.Uint32(512),
		IsAnimated:         proto.Bool(animated),
		AccessibilityLabel: label,
		MediaKeyTimestamp:  proto.Int64(now),
		Audio: &waE2E.StickerMessage_AudioMessage{AudioMessage: &waE2E.AudioMessage{
			URL:               proto.String(au.URL),
			DirectPath:        proto.String(au.DirectPath),
			MediaKey:          au.MediaKey,
			FileEncSHA256:     au.FileEncSHA256,
			FileSHA256:        au.FileSHA256,
			FileLength:        proto.Uint64(au.FileLength),
			Mimetype:          proto.String("audio/ogg; codecs=opus"),
			Seconds:           proto.Uint32(uint32(seconds)),
			PTT:               proto.Bool(true),
			MediaKeyTimestamp: proto.Int64(now),
			Waveform:          waveform,
		}},
	}}
	_, err = b.send(msg)
	return err
}

// Download guarda en destPath el archivo de un mensaje recibido (video, audio, sticker o imagen).
func (b *Bot) Download(id string, destPath string) error {
	b.mu.Lock()
	m := b.received[id]
	b.mu.Unlock()
	if m == nil {
		return errors.New("ese mensaje ya no está disponible")
	}
	var dl whatsmeow.DownloadableMessage
	switch {
	case m.GetVideoMessage() != nil:
		dl = m.GetVideoMessage()
	case m.GetAudioMessage() != nil:
		dl = m.GetAudioMessage()
	case m.GetStickerMessage() != nil:
		dl = m.GetStickerMessage()
	case m.GetImageMessage() != nil:
		dl = m.GetImageMessage()
	case docOf(m) != nil:
		dl = docOf(m)
	default:
		return errors.New("ese mensaje no tiene archivo")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 120*time.Second)
	defer cancel()
	data, err := b.cli.Download(ctx, dl)
	if err != nil {
		return err
	}
	return os.WriteFile(destPath, data, 0o600)
}

// ---------- Eventos ----------

func docOf(m *waE2E.Message) *waE2E.DocumentMessage {
	if d := m.GetDocumentMessage(); d != nil {
		return d
	}
	return m.GetDocumentWithCaptionMessage().GetMessage().GetDocumentMessage()
}

func (b *Bot) remember(id string, m *waE2E.Message) {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.received[id] = m
	b.order = append(b.order, id)
	for len(b.order) > 50 {
		delete(b.received, b.order[0])
		b.order = b.order[1:]
	}
}

func (b *Bot) onEvent(evt interface{}) {
	switch e := evt.(type) {
	case *events.Connected:
		b.listener.OnStatus("conectado")
	case *events.Disconnected:
		b.listener.OnStatus("desconectado")
	case *events.PairSuccess:
		b.listener.OnStatus("vinculado")
	case *events.LoggedOut:
		b.listener.OnStatus("sesion_cerrada")
	case *events.Message:
		b.onMessage(e)
	}
}

func (b *Bot) onMessage(e *events.Message) {
	// Solo lo que escribió el dueño, en su chat consigo mismo. Todo lo demás se ignora.
	if !e.Info.IsFromMe || !b.isSelfChat(e.Info.Chat) {
		return
	}
	if time.Since(e.Info.Timestamp) > allowedWindow {
		return
	}
	b.mu.Lock()
	mine := b.sent[e.Info.ID]
	b.mu.Unlock()
	if mine {
		return
	}
	m := e.Message
	id := e.Info.ID
	switch {
	case m.GetVideoMessage() != nil:
		v := m.GetVideoMessage()
		b.remember(id, m)
		b.listener.OnMessage("video", id, v.GetCaption(), v.GetMimetype(), int64(v.GetSeconds()))
	case m.GetAudioMessage() != nil:
		a := m.GetAudioMessage()
		b.remember(id, m)
		b.listener.OnMessage("audio", id, "", a.GetMimetype(), int64(a.GetSeconds()))
	case m.GetStickerMessage() != nil:
		b.remember(id, m)
		b.listener.OnMessage("sticker", id, "", m.GetStickerMessage().GetMimetype(), 0)
	case m.GetImageMessage() != nil:
		b.remember(id, m)
		b.listener.OnMessage("imagen", id, m.GetImageMessage().GetCaption(), m.GetImageMessage().GetMimetype(), 0)
	case docOf(m) != nil:
		d := docOf(m)
		mt := d.GetMimetype()
		kind := ""
		switch {
		case len(mt) >= 6 && mt[:6] == "video/":
			kind = "video"
		case len(mt) >= 6 && mt[:6] == "audio/":
			kind = "audio"
		}
		if kind != "" {
			b.remember(id, m)
			b.listener.OnMessage(kind, id, "", mt, 0)
		}
	case m.GetConversation() != "":
		b.listener.OnMessage("texto", id, m.GetConversation(), "", 0)
	case m.GetExtendedTextMessage().GetText() != "":
		b.listener.OnMessage("texto", id, m.GetExtendedTextMessage().GetText(), "", 0)
	}
}

// ---------- Registro ----------

type bridgeLog struct {
	l      Listener
	module string
}

func (g *bridgeLog) out(level, msg string, args ...interface{}) {
	if g.l != nil {
		g.l.OnLog(level, g.module+": "+fmt.Sprintf(msg, args...))
	}
}
func (g *bridgeLog) Warnf(msg string, args ...interface{})  { g.out("WARN", msg, args...) }
func (g *bridgeLog) Errorf(msg string, args ...interface{}) { g.out("ERROR", msg, args...) }
func (g *bridgeLog) Infof(msg string, args ...interface{})  {}
func (g *bridgeLog) Debugf(msg string, args ...interface{}) {}
func (g *bridgeLog) Sub(module string) waLog.Logger {
	return &bridgeLog{l: g.l, module: g.module + "/" + module}
}
