package otoroshi_plugins.com.cloud.apim.otoroshi.plugins.mailer

import org.apache.pekko.stream.scaladsl.{Keep, Sink, Source}
import org.apache.pekko.stream.{ActorAttributes, BoundedSourceQueue, Materializer, QueueOfferResult, StreamLimitReachedException, Supervision}
import org.apache.pekko.util.ByteString
import com.sun.mail.smtp.SMTPTransport
import org.joda.time.DateTime
import otoroshi.env.Env
import otoroshi.events.AlertEvent
import otoroshi.next.plugins.api._
import otoroshi.next.proxy.NgProxyEngineError
import otoroshi.utils.syntax.implicits._
import play.api.libs.json._
import play.api.mvc.Results

import java.io.OutputStream
import java.util.{Properties, UUID}
import java.util.concurrent.Executors
import java.util.concurrent.atomic.{AtomicLong, AtomicReference}
import javax.activation.DataHandler
import javax.mail.internet.{InternetAddress, MimeBodyPart, MimeMessage, MimeMultipart}
import javax.mail.util.ByteArrayDataSource
import javax.mail.{Message, Session}
import scala.concurrent.{ExecutionContext, Future}
import scala.util._

case class MailerApiConfiguration(
  host: String,
  port: Option[Int] = None,
  user: Option[String] = None,
  password: Option[String] = None,
  auth: Boolean = false,
  starttlsEnabled: Boolean = false,
  smtps: Boolean = true,
  maxRetries: Int = 5,
  maxBodySize: Long = MailerApiConfiguration.defaultMaxBodySize,
) extends NgPluginConfig {
  def json: JsValue = MailerApiConfiguration.format.writes(this)
}

object MailerApiConfiguration {
  val defaultMaxBodySize: Long = 32L * 1024L * 1024L
  val default = MailerApiConfiguration("")
  given format: Format[MailerApiConfiguration] = new Format[MailerApiConfiguration] {
    override def writes(o: MailerApiConfiguration): JsValue = Json.obj(
      "host" -> o.host,
      "port" -> o.port,
      "user" -> o.user,
      "password" -> o.password,
      "auth" -> o.auth,
      "starttls_enabled" -> o.starttlsEnabled,
      "smtps" -> o.smtps,
      "max_retries" -> o.maxRetries,
      "max_body_size" -> o.maxBodySize,
    )
    override def reads(json: JsValue): JsResult[MailerApiConfiguration] = Try {
      MailerApiConfiguration(
        host = json.select("host").asString,
        port = json.select("port").asOpt[Int],
        user = json.select("user").asOpt[String],
        password = json.select("password").asOpt[String],
        auth = json.select("auth").asOpt[Boolean].getOrElse(false),
        starttlsEnabled = json.select("starttls_enabled").asOpt[Boolean].getOrElse(false),
        smtps = json.select("smtps").asOpt[Boolean].getOrElse(true),
        maxRetries = json.select("max_retries").asOpt[Int].getOrElse(5),
        maxBodySize = json.select("max_body_size").asOpt[Long].getOrElse(defaultMaxBodySize),
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(e) => JsSuccess(e)
    }
  }
  val configFlow = Seq(
    "host",
    "port",
    "user",
    "password",
    "auth",
    "starttls_enabled",
    "smtps",
    "max_retries",
    "max_body_size",
  )
  val configSchema = Some(Json.obj(
    "host" -> Json.obj("type" -> "string", "label" -> "Host"),
    "port" -> Json.obj("type" -> "number", "label" -> "port"),
    "user" -> Json.obj("type" -> "string", "label" -> "Username"),
    "password" -> Json.obj("type" -> "password", "label" -> "Password"),
    "auth" -> Json.obj("type" -> "bool", "label" -> "Authentication"),
    "starttls_enabled" -> Json.obj("type" -> "bool", "label" -> "StartTLS"),
    "smtps" -> Json.obj("type" -> "bool", "label" -> "TLS"),
    "max_retries" -> Json.obj("type" -> "number", "label" -> "Max retries"),
    "max_body_size" -> Json.obj("type" -> "number", "label" -> "Max body size (bytes)"),
  ))
}

case class MailAttachment(name: String, content: ByteString, mimetype: String, disposition: String)

// TODO: support attachments
case class Mail(
   subject: String,
   from: String,
   to: Seq[String],
   cc: Seq[String],
   bcc: Seq[String],
   content: ByteString,
   mimetype: String,
   config: MailerApiConfiguration,
   tryCount: Int,
   attachments: Seq[MailAttachment],
   size: Long
) {
  def json: JsValue = Json.obj(
    "subject" -> subject,
    "from" -> from,
    "to" -> to,
    "cc" -> cc,
    "bcc" -> bcc,
    "content" -> content.utf8String,
    "mimetype" -> mimetype,
    "config" -> (config.json.asObject - "password" ++ Json.obj("password" -> "****")),
    "try_count" -> tryCount,
    "attachments" -> JsArray(attachments.map(a => Json.obj(
      "name" -> a.name,
      "content" -> a.content.encodeBase64.utf8String,
      "mimetype" -> a.mimetype,
      "disposition" -> a.disposition
    ))),
  )
}

class MailerEndpoint extends NgBackendCall {

  override def steps: Seq[NgStep] = Seq(NgStep.CallBackend)
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Custom("Mailing"), NgPluginCategory.Custom("Cloud APIM"))
  override def visibility: NgPluginVisibility = NgPluginVisibility.NgUserLand
  override def multiInstance: Boolean = true
  override def core: Boolean = true
  override def name: String = "Cloud APIM - Mailer endpoint"
  override def description: Option[String] = "This plugin provide an endpoint to send email using SMTP".some
  override def defaultConfigObject: Option[NgPluginConfig] = Some(MailerApiConfiguration.default)
  override def useDelegates: Boolean = false
  override def noJsForm: Boolean = true
  override def configFlow: Seq[String] = MailerApiConfiguration.configFlow
  override def configSchema: Option[JsObject] = MailerApiConfiguration.configSchema

  private val sendingEc = ExecutionContext.fromExecutorService(Executors.newFixedThreadPool(Runtime.getRuntime.availableProcessors() + 1))
  private val queueRef = new AtomicReference[BoundedSourceQueue[Mail]]()

  // size of the requests whose mail is not sent yet, retries included
  private val pendingSize = new AtomicLong(0L)
  private val maxPendingSize = Runtime.getRuntime.maxMemory() / 4

  override def start(env: Env): Future[Unit] = {
    env.logger.info("[Cloud APIM] the 'Mailer endpoint' plugin is available !")
    ().vfuture
  }

  private def getQueueRef()(using env: Env): BoundedSourceQueue[Mail] = queueRef.synchronized {
    if (queueRef.get() == null) {
      val stream = Source.queue[Mail](128).mapAsyncUnordered(Runtime.getRuntime.availableProcessors() + 1) { mail =>
        doSendEmail(mail)(using env)
      }.withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
      val queue = stream.toMat(Sink.ignore)(Keep.left).run()(using env.analyticsMaterializer)
      queueRef.set(queue)
    }
    queueRef.get()
  }

  private def release(mail: Mail): Unit = pendingSize.addAndGet(-mail.size)

  private def buildMessage(mail: Mail, session: Session): MimeMessage = {
    val msg = new MimeMessage(session)
    msg.setFrom(new InternetAddress(mail.from))
    mail.to.foreach(to => msg.addRecipient(Message.RecipientType.TO, new InternetAddress(to)))
    mail.cc.foreach(to => msg.addRecipient(Message.RecipientType.CC, new InternetAddress(to)))
    mail.bcc.foreach(to => msg.addRecipient(Message.RecipientType.BCC, new InternetAddress(to)))
    msg.setSubject(mail.subject)
    if (mail.attachments.isEmpty) {
      msg.setContent(mail.content.utf8String, mail.mimetype)
    } else {
      val messageBodyPart = new MimeBodyPart()
      messageBodyPart.setContent(mail.content.utf8String, mail.mimetype)
      val attachments = mail.attachments.map { att =>
        val attachmentPart = new MimeBodyPart()
        attachmentPart.setFileName(att.name)
        if (att.disposition == "inline") {
          attachmentPart.setContentID(s"<${att.name}>")
          attachmentPart.setDisposition(javax.mail.Part.INLINE)
        }
        attachmentPart.setDataHandler(new DataHandler(new ByteArrayDataSource(att.content.toArray, att.mimetype)))
        attachmentPart
      }
      val multipart = new MimeMultipart("related")
      multipart.addBodyPart(messageBodyPart)
      attachments.foreach(att => multipart.addBodyPart(att))
      msg.setContent(multipart)
    }
    // render it once, so that an invalid content fails here and not in the middle of the smtp exchange
    msg.saveChanges()
    msg.writeTo(OutputStream.nullOutputStream())
    msg
  }

  private def doSendEmail(mail: Mail)(using env: Env): Future[Either[Throwable, Unit]] = {
    val config = mail.config
    val props    = new Properties()
    val protocol = if (config.smtps) "smtps" else "smtp"
    props.put(s"mail.${protocol}.host", config.host)
    config.port.foreach(port => props.put(s"mail.${protocol}.port", port))
    props.put(s"mail.${protocol}.starttls.enable", config.starttlsEnabled)
    props.put(s"mail.${protocol}.starttls.required", config.starttlsEnabled)
    props.put(s"mail.${protocol}.ssl.checkserveridentity", true)
    props.put(s"mail.${protocol}.auth", config.auth)
    props.put(s"mail.${protocol}.connectiontimeout", 30000)
    props.put(s"mail.${protocol}.timeout", 120000)
    props.put(s"mail.${protocol}.writetimeout", 120000)

    val session   = Session.getInstance(props, null)
    val addresses = mail.to ++ mail.cc ++ mail.bcc

    def fail(message: String, t: Throwable): Unit = {
      release(mail)
      env.logger.error(s"${message} to ${addresses.mkString(", ")}, publishing alert ...", t)
      EmailSendingError(UUID.randomUUID().toString, mail).toAnalytics()
    }

    Future {
      Try(buildMessage(mail, session)) match {
        case Failure(t) =>
          // will never succeed, no need to retry
          fail("unable to build email", t)
          Left(t)
        case Success(msg) =>
          Using(session.getTransport(protocol).asInstanceOf[SMTPTransport]) { transport =>
            transport.connect(config.host, config.user.getOrElse(mail.from), config.password.orNull)
            transport.sendMessage(msg, msg.getAllRecipients)
          }
          .toEither
          .left.map { t =>
            if (mail.tryCount < config.maxRetries) {
              env.logger.error(s"error while trying to send email to ${addresses.mkString(", ")}, retrying ...", t)
              getQueueRef().offer(mail.copy(tryCount = mail.tryCount + 1)) match {
                case QueueOfferResult.Enqueued => ()
                case _ => fail("unable to retry email", t)
              }
            } else {
              fail("error while trying to send email", t)
            }
            t
          }
          .map { r =>
            release(mail)
            env.logger.info(s"email sent to ${addresses.mkString(", ")}")
            EmailSendingSuccess(UUID.randomUUID().toString, mail).toAnalytics()
            r
          }
      }
    }(using sendingEc)
  }

  private def errorResponse(status: Results.Status, error: String): Either[NgProxyEngineError, BackendCallResponse] = {
    BackendCallResponse(NgPluginHttpResponse.fromResult(status(Json.obj("queued" -> false, "error" -> error))), None).right
  }

  private def offerEmail(mail: Mail)(using env: Env): Either[NgProxyEngineError, BackendCallResponse] = {
    if (pendingSize.addAndGet(mail.size) > maxPendingSize) {
      release(mail)
      errorResponse(Results.ServiceUnavailable, "too many pending emails")
    } else {
      getQueueRef().offer(mail) match {
        case QueueOfferResult.Enqueued =>
          BackendCallResponse(NgPluginHttpResponse.fromResult(Results.Ok(Json.obj("queued" -> true))), None).right
        case result =>
          release(mail)
          result match {
            case QueueOfferResult.QueueClosed => errorResponse(Results.InternalServerError, "queue already closed")
            case QueueOfferResult.Failure(e)  => errorResponse(Results.InternalServerError, e.getMessage)
            case _                            => errorResponse(Results.InternalServerError, "email dropped")
          }
      }
    }
  }

  private def doQueueEmail(value: JsValue, size: Long, config: MailerApiConfiguration)(using env: Env): Either[NgProxyEngineError, BackendCallResponse] = {
    offerEmail(Mail(
      subject = value.select("subject").asOpt[String].getOrElse("Subject"),
      from = value.select("from").asString,
      to = value.select("to").asOpt[Seq[String]].getOrElse(Seq.empty),
      cc = value.select("cc").asOpt[Seq[String]].getOrElse(Seq.empty),
      bcc = value.select("bcc").asOpt[Seq[String]].getOrElse(Seq.empty),
      mimetype = value.select("mimetype").asOpt[String] match {
        case Some(mimetype) => mimetype
        case None if value.select("html").isDefined => "text/html; charset=utf-8"
        case None if value.select("text").isDefined => "text/plain; charset=utf-8"
        case _ => "text/html; charset=utf-8"
      },
      content = value.select("body").asOpt[String].orElse(value.select("html").asOpt[String]).orElse(value.select("text").asOpt[String]).getOrElse("").byteString,
      config = config,
      tryCount = 0,
      attachments = value.select("attachments").asOpt[Seq[JsObject]] match {
        case None => Seq.empty
        case Some(seq) => seq.map(obj => MailAttachment(
          obj.select("name").asString,
          obj.select("content").asString.byteString.decodeBase64,
          obj.select("mimetype").asOpt[String].getOrElse("application/octet-stream"),
          obj.select("disposition").asOpt[String].getOrElse("attachment"),
        ))
      },
      size = size
    ))
  }

  override def callBackend(ctx: NgbBackendCallContext, delegates: () => Future[Either[NgProxyEngineError, BackendCallResponse]])(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    val config = ctx.cachedConfig(internalName)(MailerApiConfiguration.format).getOrElse(MailerApiConfiguration.default)
    if (ctx.request.method == "POST" && ctx.request.hasBody && ctx.request.contentType.contains("application/json")) {
      ctx.request.body.limitWeighted(config.maxBodySize)(_.size.toLong).runFold(ByteString.empty)(_ ++ _).map { bodyRaw =>
        doQueueEmail(Json.parse(bodyRaw.utf8String), bodyRaw.size.toLong, config)
      }.recover {
        case _: StreamLimitReachedException => errorResponse(Results.EntityTooLarge, "request body too large")
      }
    } else {
      BackendCallResponse(NgPluginHttpResponse.fromResult(Results.NotFound(Json.obj("error" -> "not found"))), None).rightf
    }
  }
}

case class EmailSendingError(
   `@id`: String,
   mail: Mail,
   `@timestamp`: DateTime = DateTime.now()
) extends AlertEvent {

  override def `@service`: String   = "Otoroshi"
  override def `@serviceId`: String = "--"

  override def fromOrigin: Option[String]    = None
  override def fromUserAgent: Option[String] = None

  override def toJson(using _env: Env): JsValue =
    Json.obj(
      "@id"           -> `@id`,
      "@timestamp"    -> play.api.libs.json.JodaWrites.JodaDateTimeNumberWrites.writes(`@timestamp`),
      "@type"         -> `@type`,
      "@product"      -> _env.eventsName,
      "@serviceId"    -> `@serviceId`,
      "@service"      -> `@service`,
      "@env"          -> "prod",
      "alert"         -> "EmailSendingError",
      "mail" -> mail.json,
    )
}


case class EmailSendingSuccess(
                              `@id`: String,
                              mail: Mail,
                              `@timestamp`: DateTime = DateTime.now()
                            ) extends AlertEvent {

  override def `@service`: String   = "Otoroshi"
  override def `@serviceId`: String = "--"

  override def fromOrigin: Option[String]    = None
  override def fromUserAgent: Option[String] = None

  override def toJson(using _env: Env): JsValue =
    Json.obj(
      "@id"           -> `@id`,
      "@timestamp"    -> play.api.libs.json.JodaWrites.JodaDateTimeNumberWrites.writes(`@timestamp`),
      "@type"         -> `@type`,
      "@product"      -> _env.eventsName,
      "@serviceId"    -> `@serviceId`,
      "@service"      -> `@service`,
      "@env"          -> "prod",
      "alert"         -> "EmailSendingSuccess",
      "mail" -> mail.json,
    )
}