package mill.api

import mill.api.daemon.MillException
import mill.constants.ConfigConstants

/**
 * Which backend resolves the classpath dependencies of `JavaModule`s: Coursier (the
 * default) or Maven Resolver (`mill-resolver-backend: maven`, experimental).
 *
 * The launcher reads the `mill-resolver-backend` config key (`.mill-resolver-backend`,
 * `.config/mill-resolver-backend` or the build header) and passes a non-default value to
 * the daemon as the system property `mill.resolver.backend`.
 */
private[mill] enum ResolverType {
  case Coursier
  case Maven
}

private[mill] object ResolverType {

  /**
   * Parse a `mill-resolver-backend` value, case-insensitively. An unknown value is a
   * [[MillException]], which Mill reports as its message alone, without a stack trace.
   */
  def parse(s: String): ResolverType =
    s.toLowerCase match {
      case "coursier" => ResolverType.Coursier
      case "maven" => ResolverType.Maven
      case other =>
        val valid = ResolverType.values.map(_.toString.toLowerCase).mkString(", ")
        throw MillException(
          s"${ConfigConstants.millResolverBackend}: Unknown resolver backend '$other'. " +
            s"Valid values: $valid"
        )
    }

  /**
   * The resolver backend of this daemon, read from `sys.props("mill.resolver.backend")`,
   * defaulting to [[Coursier]].
   */
  def current: ResolverType =
    sys.props.get("mill.resolver.backend").fold(ResolverType.Coursier)(parse)
}
