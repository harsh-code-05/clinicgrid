import { Link, useMatch, useNavigate, useSearchParams } from 'react-router-dom';
import { useContext, useEffect, useState } from 'react';
import { AuthContext } from '../context/useAuth';
import { getPortalForRole } from '../utils/authPortal';
import logoMark from '../assets/discovery/hms-cross.svg';
import './PublicLayout.css';

export function HmsLogo({ reversed = false }) {
  return (
    <Link className={`hms-logo ${reversed ? 'hms-logo--reversed' : ''}`} to="/" aria-label="HMS home">
      <span className="hms-logo__mark"><img src={logoMark} alt="" /></span>
      <span className="hms-logo__words"><strong>HMS</strong><small>Healthcare discovery</small></span>
    </Link>
  );
}

export function PublicHeader() {
  const [open, setOpen] = useState(false);
  const [loggingOut, setLoggingOut] = useState(false);
  const [logoutError, setLogoutError] = useState('');
  const auth = useContext(AuthContext);
  const user = auth?.user ?? null;
  const loading = Boolean(auth?.loading);
  const logout = auth?.logout;
  const authRedirectSuppressed = Boolean(auth?.authRedirectSuppressed);
  const clearAuthRedirectSuppression = auth?.clearAuthRedirectSuppression;
  const portal = getPortalForRole(user?.role);

  const navigate = useNavigate();
  const onDiscoveryPage = useMatch('/discover') !== null;
  const [searchParams] = useSearchParams();
  const isVideoMode = searchParams.get('mode') === 'VIDEO';
  const findDoctorsActive = onDiscoveryPage && !isVideoMode;
  const videoActive = onDiscoveryPage && isVideoMode;
  const close = () => setOpen(false);

  useEffect(() => {
    if (!loading && !user && authRedirectSuppressed && typeof clearAuthRedirectSuppression === 'function') {
      clearAuthRedirectSuppression();
    }
  }, [loading, user, authRedirectSuppressed, clearAuthRedirectSuppression]);

  const handleLogout = async () => {
    if (loggingOut || typeof logout !== 'function') return;
    setLoggingOut(true);
    setLogoutError('');
    try {
      await logout();
      close();
    } catch (err) {
      console.error('Logout error:', err);
      setLogoutError('Unable to sign out right now. Please try again.');
    } finally {
      setLoggingOut(false);
    }
  };

  return (
    <header className="public-header">
      <div className="public-header__inner">
        <HmsLogo />
        <button className="public-header__menu" type="button" aria-expanded={open} aria-controls="public-navigation" onClick={() => setOpen((value) => !value)}>
          <span className="sr-only">{open ? 'Close navigation' : 'Open navigation'}</span><span aria-hidden="true">☰</span>
        </button>
        <nav id="public-navigation" className={`public-nav ${open ? 'public-nav--open' : ''}`} aria-label="Primary navigation">
          <Link
            to="/discover"
            className={findDoctorsActive ? 'active' : undefined}
            aria-current={findDoctorsActive ? 'page' : undefined}
            onClick={close}
          >
            Find Doctors
          </Link>
          <Link
            to="/discover?mode=VIDEO"
            className={videoActive ? 'active' : undefined}
            aria-current={videoActive ? 'page' : undefined}
            onClick={close}
          >
            Video Consultation
          </Link>
          <Link to="/register/doctor" onClick={close}>For Doctors</Link>
          {!loading && (
            <div className="public-nav__auth">
              {user ? (
                <>
                  {portal && (
                    <Link to={portal.path} onClick={close}>{portal.label}</Link>
                  )}
                  <button
                    type="button"
                    className="public-nav__signout"
                    onClick={handleLogout}
                    disabled={loggingOut}
                  >
                    {loggingOut ? 'Signing Out…' : 'Sign Out'}
                  </button>
                </>
              ) : (
                <>
                  <Link to="/login" onClick={close}>Log In</Link>
                  <Link to="/register/patient" onClick={close}>Sign Up</Link>
                </>
              )}
            </div>
          )}
        </nav>
        <div className="public-header__actions">
          <span className="public-location" aria-label="Current city">⌾ Kanpur</span>
          {loading ? (
            <span className="public-header__auth-loading" aria-busy="true" aria-label="Verifying session" />
          ) : user ? (
            <>
              {portal && (
                <Link className="hms-button" to={portal.path}>{portal.label}</Link>
              )}
              <button
                className="hms-button hms-button--outline"
                type="button"
                onClick={handleLogout}
                disabled={loggingOut}
              >
                {loggingOut ? 'Signing Out…' : 'Sign Out'}
              </button>
            </>
          ) : (
            <>
              <Link className="hms-button hms-button--outline" to="/login">Log In</Link>
              <button className="hms-button" type="button" onClick={() => navigate('/register/patient')}>Sign Up</button>
            </>
          )}
        </div>
      </div>
      {logoutError && (
        <div className="public-header__logout-error" role="alert">
          {logoutError}
        </div>
      )}
    </header>
  );
}

export function PublicFooter() {
  return (
    <footer className="public-footer">
      <div className="public-footer__top">
        <div><HmsLogo reversed /><p>Healthcare discovery for India.</p></div>
        <div><strong>Explore</strong><Link to="/">About HMS</Link><Link to="/discover">Find Doctors</Link><Link to="/register/doctor">For Doctors</Link></div>
        <div><strong>Support</strong><span>Help and Support</span><span>Privacy Policy</span><span>Terms of Service</span></div>
      </div>
      <div className="public-footer__bottom">HMS · Healthcare Discovery Platform</div>
    </footer>
  );
}
