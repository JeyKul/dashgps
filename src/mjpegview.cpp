#include "mjpegview.h"

#include <QNetworkAccessManager>
#include <QNetworkReply>
#include <QPainter>
#include <QTimer>

MjpegView::MjpegView(QWidget *parent)
    : QWidget(parent), m_net(new QNetworkAccessManager(this)), m_watchdog(new QTimer(this)) {
    setMinimumSize(240, 135);
    setAttribute(Qt::WA_OpaquePaintEvent);
    setAccessibleName(tr("Live view"));
    m_watchdog->setInterval(4000);
    connect(m_watchdog, &QTimer::timeout, this, [this] {
        emit stalled();
        restart();
    });
}

void MjpegView::start(const QUrl &url) {
    m_url = url;
    restart();
}

void MjpegView::stop() {
    m_watchdog->stop();
    if (m_reply) {
        m_reply->disconnect(this);
        m_reply->abort();
        m_reply->deleteLater();
        m_reply = nullptr;
    }
    m_buf.clear();
}

void MjpegView::restart() {
    stop();
    if (!m_url.isValid()) return;
    m_message = tr("Connecting to live view…");
    update();
    m_reply = m_net->get(QNetworkRequest(m_url));
    connect(m_reply, &QNetworkReply::readyRead, this, &MjpegView::data);
    connect(m_reply, &QNetworkReply::finished, this, [this] {
        // the stream ended (camera busy, mode change): try again shortly
        if (!m_reply) return;
        m_reply->deleteLater();
        m_reply = nullptr;
        m_message = tr("Live view interrupted, reconnecting…");
        update();
        QTimer::singleShot(1500, this, [this] { if (!m_reply && m_url.isValid()) restart(); });
    });
    m_watchdog->start();
}

void MjpegView::data() {
    m_buf += m_reply->readAll();
    // Frames are JPEGs between part headers; find them by SOI/EOI markers,
    // which is robust against the boundary and header details.
    for (;;) {
        int soi = m_buf.indexOf("\xff\xd8");
        if (soi < 0) { if (m_buf.size() > 1) m_buf = m_buf.right(1); break; }
        int eoi = m_buf.indexOf("\xff\xd9", soi + 2);
        if (eoi < 0) {
            if (soi > 0) m_buf.remove(0, soi);
            break;
        }
        QImage img;
        if (img.loadFromData(reinterpret_cast<const uchar *>(m_buf.constData() + soi), eoi + 2 - soi, "JPG")) {
            m_frame = img;
            m_message.clear();
            m_watchdog->start();
            update();
        }
        m_buf.remove(0, eoi + 2);
    }
    if (m_buf.size() > 8 * 1024 * 1024) m_buf.clear();
}

void MjpegView::paintEvent(QPaintEvent *) {
    QPainter p(this);
    p.fillRect(rect(), Qt::black);
    if (!m_frame.isNull()) {
        QSize s = m_frame.size().scaled(size(), Qt::KeepAspectRatio);
        QRect r(QPoint((width() - s.width()) / 2, (height() - s.height()) / 2), s);
        p.setRenderHint(QPainter::SmoothPixmapTransform);
        p.drawImage(r, m_frame);
    }
    if (!m_message.isEmpty()) {
        p.setPen(Qt::white);
        p.drawText(rect(), Qt::AlignCenter | Qt::TextWordWrap, m_message);
    }
}
